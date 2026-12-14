package com.sanbuff.ai.agent;

/** 任务库查询结果行（Cursor 的最小可移植子集）。 */
public interface TaskRows extends java.io.Closeable {
    boolean moveToNext();

    boolean moveToFirst();

    int getColumnCount();

    int getColumnIndexOrThrow(String name);

    String getColumnName(int i);

    int getCount();

    String getString(int i);

    long getLong(int i);

    int getInt(int i);

    boolean isNull(int i);

    int getColumnIndex(String name);

    @Override
    void close();
}
