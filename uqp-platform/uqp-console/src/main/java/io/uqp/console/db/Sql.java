package io.uqp.console.db;

import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.statement.SqlStatement;
import org.jdbi.v3.core.statement.Update;

import java.sql.Types;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Plain INSERT / UPDATE from a column map. Column names always come from the console's own field lists, never from
 * request data; values are bound as parameters.
 */
public final class Sql
{
    private Sql() {}

    public static void insert(Handle handle, String table, Map<String, Object> row)
    {
        bindAll(handle.createUpdate(insertSql(table, row)), row).execute();
    }

    /** Inserts a row and returns its generated {@code id}. */
    public static long insertReturningId(Handle handle, String table, Map<String, Object> row)
    {
        return bindAll(handle.createUpdate(insertSql(table, row)), row)
                .executeAndReturnGeneratedKeys("id")
                .mapTo(Long.class)
                .one();
    }

    /** Updates the non-key columns of the row identified by the key columns; returns the number of rows changed. */
    public static int update(Handle handle, String table, Map<String, Object> row, Set<String> keyColumns)
    {
        String set = row.keySet().stream()
                .filter(c -> !keyColumns.contains(c))
                .map(c -> c + " = :" + c)
                .collect(Collectors.joining(", "));
        String where = keyColumns.stream()
                .map(c -> c + " = :" + c)
                .collect(Collectors.joining(" AND "));
        Update update = handle.createUpdate("UPDATE " + table + " SET " + set + " WHERE " + where);
        return bindAll(update, row).execute();
    }

    /** True when the table exists in the connection's database. */
    public static boolean tableExists(Handle handle, String table)
    {
        return handle.createQuery("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = :t")
                .bind("t", table)
                .mapTo(Integer.class)
                .one() > 0;
    }

    private static String insertSql(String table, Map<String, Object> row)
    {
        String columns = String.join(", ", row.keySet());
        String values = row.keySet().stream().map(c -> ":" + c).collect(Collectors.joining(", "));
        return "INSERT INTO " + table + " (" + columns + ") VALUES (" + values + ")";
    }

    private static <T extends SqlStatement<T>> T bindAll(T statement, Map<String, Object> row)
    {
        row.forEach((column, value) -> {
            if (value == null) {
                statement.bindNull(column, Types.NULL);
            }
            else {
                statement.bind(column, value);
            }
        });
        return statement;
    }
}
