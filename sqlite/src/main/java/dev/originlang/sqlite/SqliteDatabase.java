package dev.originlang.sqlite;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OriginLang SQLite Java 封装：基于 sqlite-jdbc（内嵌官方 SQLite）。
 */
public final class SqliteDatabase implements AutoCloseable {

    /** 事务内执行的函数式接口，允许抛出受检异常 SQLException。 */
    @FunctionalInterface
    public interface SqlFunction<T> {
        T apply(Connection connection) throws SQLException;
    }

    /** 更新语句结果：受影响行数与最后插入行 id。 */
    public record UpdateResult(long changes, long lastInsertId) {}

    private final Connection connection;

    private SqliteDatabase(Connection connection) throws SQLException {
        this.connection = connection;
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA foreign_keys = ON");
        }
    }

    /** 打开（不存在时创建）指定路径的数据库文件。 */
    public static SqliteDatabase open(Path path) throws SQLException {
        return open(path.toString());
    }

    /** 打开（不存在时创建）指定路径的数据库文件。 */
    public static SqliteDatabase open(String path) throws SQLException {
        return new SqliteDatabase(DriverManager.getConnection("jdbc:sqlite:" + path));
    }

    /** 打开内存数据库。 */
    public static SqliteDatabase openInMemory() throws SQLException {
        return open(":memory:");
    }

    /** 执行单条 SQL（写入或 DDL），返回受影响行数；DDL 通常返回 0。 */
    public int execute(String sql, Object... params) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            return statement.executeUpdate();
        }
    }

    /** 执行单条写入 SQL，同时返回受影响行数与最后插入行 id。 */
    public UpdateResult executeUpdate(String sql, Object... params) throws SQLException {
        int changes = execute(sql, params);
        return new UpdateResult(changes, lastInsertRowId());
    }

    /**
     * 执行查询，按列名返回每行 LinkedHashMap。
     * 值转换为 Integer/Long/Double/String/byte[]/null。
     */
    public List<Map<String, Object>> query(String sql, Object... params) throws SQLException {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, params);
            try (ResultSet resultSet = statement.executeQuery()) {
                ResultSetMetaData meta = resultSet.getMetaData();
                int columns = meta.getColumnCount();
                while (resultSet.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= columns; i++) {
                        row.put(meta.getColumnLabel(i), readValue(resultSet, i, meta.getColumnType(i)));
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    /** 在事务中执行 fn：正常返回提交，抛出异常回滚。 */
    public <T> T transaction(SqlFunction<T> fn) throws SQLException {
        connection.setAutoCommit(false);
        try {
            T result = fn.apply(connection);
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException | Error e) {
            try {
                connection.rollback();
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    /** 返回当前连接最后一次 INSERT 生成的行 id。 */
    public long lastInsertRowId() throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT last_insert_rowid()")) {
            return resultSet.next() ? resultSet.getLong(1) : 0L;
        }
    }

    /** 返回底层 SQLite 引擎版本（SELECT sqlite_version()）。 */
    public static String version() throws SQLException {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement statement = conn.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT sqlite_version()")) {
            return resultSet.next() ? resultSet.getString(1) : "";
        }
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }

    private static void bind(PreparedStatement statement, Object... params) throws SQLException {
        if (params == null) {
            return;
        }
        for (int i = 0; i < params.length; i++) {
            if (params[i] == null) {
                statement.setNull(i + 1, Types.NULL);
            } else {
                statement.setObject(i + 1, params[i]);
            }
        }
    }

    private static Object readValue(ResultSet resultSet, int index, int sqlType) throws SQLException {
        switch (sqlType) {
            case Types.INTEGER, Types.BIGINT, Types.SMALLINT, Types.TINYINT -> {
                long value = resultSet.getLong(index);
                if (resultSet.wasNull()) {
                    return null;
                }
                return (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE)
                        ? (Object) (int) value
                        : (Object) value;
            }
            case Types.FLOAT, Types.DOUBLE, Types.REAL -> {
                double value = resultSet.getDouble(index);
                return resultSet.wasNull() ? null : value;
            }
            case Types.BLOB, Types.BINARY, Types.VARBINARY -> {
                return resultSet.getBytes(index);
            }
            default -> {
                return resultSet.getObject(index);
            }
        }
    }
}
