package com.sanbuff.ai.agent;

/**
 * 任务库端口（平台中立）。Android 实现是 SQLite（com.sanbuff.ai.platform.SqliteTaskStore），
 * 云端可换 JDBC/SQLite/Postgres。
 */
public interface TaskStore {
    /** SELECT 表查询（groupBy/having 不用）。 */
    TaskRows query(String table, String[] columns, String where, String[] args,
                   String groupBy, String having, String orderBy, String limit);

    /** 不带 limit 的便捷重载。 */
    default TaskRows query(String table, String[] columns, String where, String[] args,
                           String groupBy, String having, String orderBy) {
        return query(table, columns, where, args, groupBy, having, orderBy, null);
    }

    /** 原生 SELECT。 */
    TaskRows rawQuery(String sql, String[] args);

    /** INSERT OR REPLACE。 */
    boolean insertOrReplace(String table, TaskValues values);

    /** INSERT；返回 rowId（<0 失败）。 */
    long insert(String table, TaskValues values);

    /** UPDATE；返回影响行数。 */
    int update(String table, TaskValues values, String where, String[] args);

    /** DELETE；返回影响行数。 */
    int delete(String table, String where, String[] args);

    /** DDL / 表达式更新（只能判断成败）。 */
    int exec(String sql, Object[] args);

    /** 库文件占用字节（db + wal）。 */
    long sizeBytes();
}
