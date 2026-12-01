package lab.hbase;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.hbase.HBaseConfiguration;
import org.apache.hadoop.hbase.TableName;
import org.apache.hadoop.hbase.client.Admin;
import org.apache.hadoop.hbase.client.BufferedMutator;
import org.apache.hadoop.hbase.client.CheckAndMutate;
import org.apache.hadoop.hbase.client.ColumnFamilyDescriptorBuilder;
import org.apache.hadoop.hbase.client.Connection;
import org.apache.hadoop.hbase.client.ConnectionFactory;
import org.apache.hadoop.hbase.client.Get;
import org.apache.hadoop.hbase.client.Put;
import org.apache.hadoop.hbase.client.Result;
import org.apache.hadoop.hbase.client.ResultScanner;
import org.apache.hadoop.hbase.client.RowMutations;
import org.apache.hadoop.hbase.client.Scan;
import org.apache.hadoop.hbase.client.Table;
import org.apache.hadoop.hbase.client.TableDescriptorBuilder;
import org.apache.hadoop.hbase.client.WrongRowIOException;
import org.apache.hadoop.hbase.util.Bytes;

public class OrderClientLab {
    private static final byte[] FAMILY = Bytes.toBytes("d");
    private static final byte[] STATE = Bytes.toBytes("state");
    private static final byte[] PAYMENT = Bytes.toBytes("payment_id");
    private static final byte[] ATTEMPTS = Bytes.toBytes("attempts");
    private static final byte[] FIRST_ORDER = Bytes.toBytes("u07#001");
    private static final long EVENT_TIME = 1_700_000_000_000L;

    public static void main(String[] args) throws Exception {
        Configuration config = HBaseConfiguration.create();
        config.set("hbase.zookeeper.quorum", System.getenv().getOrDefault("HBASE_ZK_QUORUM", "localhost"));
        config.set("hbase.zookeeper.property.clientPort", System.getenv().getOrDefault("HBASE_ZK_PORT", "2181"));

        TableName name = TableName.valueOf("review_java_" + UUID.randomUUID());
        try (Connection connection = ConnectionFactory.createConnection(config);
             Admin admin = connection.getAdmin()) {
            System.out.println("Creating lab table " + name);
            admin.createTable(TableDescriptorBuilder.newBuilder(name)
                    .setColumnFamily(ColumnFamilyDescriptorBuilder.newBuilder(FAMILY).setMaxVersions(3).build())
                    .build());
            try (Table table = connection.getTable(name)) {
                populateAndRead(table);
                scanOrders(table);
                payOnce(table);
                checkRowBoundary();
                bufferedReplay(connection, table);
                replayIncrement(table);
            } finally {
                admin.disableTable(name);
                admin.deleteTable(name);
            }
        }
        System.out.println("PASS java-client");
    }

    private static Put newOrder(String row) {
        return new Put(Bytes.toBytes(row)).addColumn(FAMILY, STATE, EVENT_TIME, Bytes.toBytes("NEW"));
    }

    private static void populateAndRead(Table table) throws IOException {
        table.put(List.of(newOrder("u07#002"), newOrder("u08#001"), newOrder("u07#001")));
        Result found = table.get(new Get(FIRST_ORDER).addColumn(FAMILY, STATE));
        Result missing = table.get(new Get(Bytes.toBytes("u99#001")).addColumn(FAMILY, STATE));
        String state = Bytes.toString(found.getValue(FAMILY, STATE));
        require("NEW".equals(state) && missing.isEmpty(), "point lookup or missing row");
        System.out.println("Get u07#001=" + state + ", u99#001 empty=" + missing.isEmpty());
    }

    private static void scanOrders(Table table) throws IOException {
        Scan scan = new Scan().withStartRow(FIRST_ORDER, true)
                .withStopRow(Bytes.toBytes("u08#001"), false).addColumn(FAMILY, STATE);
        List<String> rows = new ArrayList<>();
        try (ResultScanner scanner = table.getScanner(scan)) {
            for (Result order : scanner) {
                rows.add(Bytes.toString(order.getRow()));
            }
        }
        require(rows.equals(List.of("u07#001", "u07#002")), "scan boundaries or order: " + rows);
        System.out.println("Scan " + rows);
    }

    private static void payOnce(Table table) throws IOException {
        RowMutations updates = RowMutations.of(List.of(
                new Put(FIRST_ORDER).addColumn(FAMILY, STATE, EVENT_TIME + 1, Bytes.toBytes("PAID")),
                new Put(FIRST_ORDER).addColumn(FAMILY, PAYMENT, EVENT_TIME + 1, Bytes.toBytes("pay-42"))));
        CheckAndMutate payment = CheckAndMutate.newBuilder(FIRST_ORDER)
                .ifEquals(FAMILY, STATE, Bytes.toBytes("NEW")).build(updates);
        boolean first = table.checkAndMutate(payment).isSuccess();
        boolean replay = table.checkAndMutate(payment).isSuccess();
        Result order = table.get(new Get(FIRST_ORDER).addColumn(FAMILY, STATE).addColumn(FAMILY, PAYMENT));
        String state = Bytes.toString(order.getValue(FAMILY, STATE));
        String paymentId = Bytes.toString(order.getValue(FAMILY, PAYMENT));
        require(first && !replay && "PAID".equals(state) && "pay-42".equals(paymentId), "payment replay");
        System.out.printf("Payment first=%s, replay=%s, state=%s, id=%s%n", first, replay, state, paymentId);
    }

    private static void checkRowBoundary() throws IOException {
        try {
            RowMutations.of(List.of(newOrder("u07#001"), newOrder("u07#002")));
            throw new IllegalStateException("RowMutations unexpectedly accepted two row keys");
        } catch (WrongRowIOException expected) {
            System.out.println("Cross-row RowMutations rejected");
        }
    }

    private static void bufferedReplay(Connection connection, Table table) throws IOException {
        // Two batches replay the same events, including their original timestamps.
        try (BufferedMutator mutator = connection.getBufferedMutator(table.getName())) {
            for (int attempt = 0; attempt < 2; attempt++) {
                mutator.mutate(List.of(newOrder("u09#001"), newOrder("u09#002")));
                mutator.flush();
            }
        }
        for (String row : List.of("u09#001", "u09#002")) {
            Result saved = table.get(new Get(Bytes.toBytes(row)).addColumn(FAMILY, STATE).readVersions(3));
            require(saved.size() == 1 && saved.rawCells()[0].getTimestamp() == EVENT_TIME
                    && "NEW".equals(Bytes.toString(saved.getValue(FAMILY, STATE))), "buffered replay for " + row);
            System.out.println("Buffered " + row + ", versions=" + saved.size());
        }
    }

    private static void replayIncrement(Table table) throws IOException {
        long first = table.incrementColumnValue(FIRST_ORDER, FAMILY, ATTEMPTS, 1);
        long replay = table.incrementColumnValue(FIRST_ORDER, FAMILY, ATTEMPTS, 1);
        require(first == 1 && replay == 2, "two application-level increments");
        System.out.printf("Increment first=%d, replay=%d%n", first, replay);
    }

    private static void require(boolean condition, String check) {
        if (!condition) {
            throw new IllegalStateException("Failed check: " + check);
        }
    }
}
