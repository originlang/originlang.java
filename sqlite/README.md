# originlang-sqlite-java

基于 [sqlite-jdbc](https://github.com/xerial/sqlite-jdbc)（内嵌官方 SQLite 3.55.0）的 SQLite Java 封装。

## 能力
- `SqliteDatabase.open(Path/String)`、`openInMemory()` 打开文件/内存数据库
- `execute` 执行写入与 DDL；`executeUpdate` 返回 `UpdateResult(changes, lastInsertId)`
- `query` 按列名返回 `List<Map<String, Object>>`（`LinkedHashMap` 保序，值转 Integer/Long/Double/String/byte[]/null）
- `transaction(SqlFunction<T>)` 事务模板：正常提交，异常回滚（允许 `SQLException`）
- `lastInsertRowId()`、`version()`、`close()`（实现 `AutoCloseable`）

```java
import dev.originlang.sqlite.SqliteDatabase;
import java.util.Map;

try (SqliteDatabase db = SqliteDatabase.openInMemory()) {
    db.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, name TEXT)");
    var result = db.executeUpdate("INSERT INTO t(name) VALUES (?)", "a");
    System.out.println(result.lastInsertId());          // 1
    for (Map<String, Object> row : db.query("SELECT * FROM t")) {
        System.out.println(row);                        // {id=1, name=a}
    }
    db.transaction(conn -> {
        db.execute("INSERT INTO t(name) VALUES (?)", "b");
        return null;
    });
}
System.out.println(SqliteDatabase.version());
```

## 依赖
- `org.xerial:sqlite-jdbc:3.55.0.0`（内嵌官方 SQLite 3.55.0）

## 构建

```bash
cd sqlite && mvn test
cd sqlite && mvn -q -DskipTests package
```
