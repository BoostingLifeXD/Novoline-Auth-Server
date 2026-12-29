# Novoline 多用户验证服务（HTTP + MariaDB）

客户端 `GuiLogin` 通过 HTTP 向这个服务验证 "用户名 ↔ UID"。
数据库和账号信息留在服务端，客户端里不含数据库密码。

## 1. 数据库

在 MariaDB（192.168.1.2）里执行 `schema.sql`：

```sql
CREATE TABLE IF NOT EXISTS users (
    id INT NOT NULL AUTO_INCREMENT,
    username VARCHAR(64) NOT NULL,
    uid VARCHAR(64) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_users_username (username),
    UNIQUE KEY uq_users_uid (uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO users (username, uid) VALUES ('BoostingLife', '3381');
```

新增用户：`INSERT INTO users (username, uid) VALUES ('某用户名', '某UID');`

## 2. 启动服务

前提：JDK 8+ 和 MySQL/MariaDB JDBC 驱动（如 `mysql-connector-j-8.0.33.jar`）。

1. **复制 `env.bat.example` 为 `env.bat`**，把里面的数据库连接信息改成你的：
   `NOVOLINE_DB_HOST / NOVOLINE_DB_PORT / NOVOLINE_DB_NAME / NOVOLINE_DB_USER / NOVOLINE_DB_PASS`。
   （`env.bat` 已被 `.gitignore` 忽略，不会提交；`DB_HOST` 用 `127.0.0.1` 或数据库所在 IP；
   服务端口在 `AuthServer.java` 的 `PORT`（默认 8080），改的话要和客户端 `UserAuth.BASE_URL` 一致。）
   注意：`env.bat` 里密码若含 `%` 要写成 `%%`（cmd 会展开 `%`）；`^` 直接写即可。
2. 编译运行（`run.bat` 会自动读取 `env.bat`）：

```bat
javac AuthServer.java
java -cp ".;mysql-connector-j-8.0.33.jar" AuthServer
```

（Linux 下 classpath 分隔符是 `:`）

## 3. 客户端

客户端 `cc/novoline/auth/UserAuth.java`：

```java
private static final String BASE_URL = "http://192.168.1.2:8080";
private static final String VERIFY_PATH = "/auth/verify";
```

`BASE_URL` 改成服务的 IP:端口即可。

`GuiLogin` 登录时可能出现的状态：
- `Please enter your username.` / `Please enter your UID.` — 输入为空
- `Username or UID is unauthorized. Contact the admins.` — 服务返回 `{"ok":false}`，或连接失败
- `Logging in` → `Success` — 验证通过

## 4. 接口

```
GET /auth/verify?username=<urlencoded>&uid=<urlencoded>
→ 200 {"ok":true}
→ 200 {"ok":false}
```

## 5. 防火墙

客户端机器需要能访问 `192.168.1.2:8080`（在数据库机器上放行 8080 入站）。

## 6. 排查

- 用浏览器/ PowerShell 打开 `http://192.168.1.2:8080/auth/verify?username=BoostingLife&uid=3381`
  → 应返回 `{"ok":true}`；错误账号返回 `{"ok":false}`。
- 如果返回 500（服务端异常），新版 `AuthServer` 会在响应体里带 `"error"` 字段，
  也会把堆栈打在控制台窗口里 —— 看那个窗口。
- 常见原因：数据库表没建 / 数据库密码不对 / 服务进程是改了配置之前启动的（要关掉窗口重新运行 `run.bat`）。
- 建表：执行 `schema.sql`（或在 MariaDB 里手敲那段 CREATE TABLE）。
- 端口：客户端 `UserAuth.BASE_URL` 里是 `http://192.168.1.2:8080`，
  服务端 `AuthServer.PORT` 默认 8080，两边要一致。

## 7. HWID（设备绑定）

首次登录成功时，服务端会把客户端上报的 HWID 写入 `users.hwid`；
之后该账号**只能在这台机器上登录**，换机器会返回 `{"ok":false,"reason":"hwid_mismatch"}`。

- 客户端：`cc/novoline/auth/HwId.java` 用 Windows 注册表 `MachineGuid` + CPU/计算机名/系统信息
  算 SHA-256（原始机器信息不会离开客户端）。
- 登录请求：`GET /auth/verify?username=..&uid=..&hwid=..`
- 服务端：`hwid` 为空就先写入（绑定）；已绑定则必须相等。
- 换电脑要重新绑定：
  `UPDATE users SET hwid = NULL WHERE username = '某用户名';`
- 新库/旧库：`schema.sql` 里已含 `hwid` 列；旧库执行
  `ALTER TABLE users ADD COLUMN hwid VARCHAR(64) NULL;`

## 8. 全员显示 (username) 标签

客户端登录时会把自己的 **Minecraft 账号名**（`mc` 参数）上报，服务端存到 `users.mc_name`。
新增接口：

```
GET /auth/roster
-> {"users":[{"mc":"玩家名","username":"BoostingLife"}, ...]}
```

客户端 `cc/novoline/auth/UserRoster.java` 缓存这个名册（60 秒刷新一次，登录成功立刻刷新一次），
于是：

- 玩家列表（Tab）：每个注册玩家都显示 `玩家名 (username)`，不只是自己。
- 聊天：消息里所有注册玩家的名字后面都会加上 `(username)`。

旧库升级：

```sql
ALTER TABLE users ADD COLUMN mc_name VARCHAR(32) NULL;
```

重启服务端后，`/auth/roster` 才会出现。

## 9. IRC（客户端用户聊天频道）

在游戏聊天框输入：

```
.irc 你好，这是服务器
```

- 客户端把消息 POST/GET 到验证服务的 `/irc/send?username=..&mc=..&text=..`
- 服务端存进 `irc_messages` 表
- 其他客户端每 2 秒轮询 `/irc/poll?since=<lastId>`，把新消息打印到聊天栏
  （格式 `[IRC] 发送者: 内容`）

数据库表（schema.sql 里已有）：

```sql
CREATE TABLE IF NOT EXISTS irc_messages (
    id       INT          NOT NULL AUTO_INCREMENT,
    username VARCHAR(64)  NOT NULL,
    mc_name  VARCHAR(32)  NULL,
    text     VARCHAR(512)  NOT NULL,
    ts       BIGINT       NOT NULL,
    PRIMARY KEY (id),
    KEY idx_irc_ts (ts)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

接口：

```
GET /irc/send?username=..&mc=..&text=..
-> {"ok":true}

GET /irc/poll?since=<id>
-> {"messages":[{"id":1,"username":"..","mc":"..","text":".."}, ...]}
```

注：`.irc <message>` 在 `EntityPlayerSP.sendChatMessage` 里**先被拦截**（因为通用命令路径会把整条消息转小写），
所以消息大小写会保留。

## 10. 用户组（仅用颜色区分，不显示组名）

`users.role` 列决定用户名颜色：

| role | 颜色 | 颜色代码 |
|---|---|---|
| Default | 浅绿 | §a |
| Beta | 青色 | §b |
| Admin | 红色 | §c |
| Youtube | 粉色 | §d |

- `/auth/verify` 成功时返回 `{"ok":true,"role":"Admin"}`
- `/auth/roster` 每条带 `role`
- `/irc/poll` 每条带 `role`（由 users 表 join 出来）

改角色：

```sql
UPDATE users SET role = 'Admin' WHERE username = 'BoostingLife';
UPDATE users SET role = 'Beta'  WHERE username = 'xxx';
UPDATE users SET role = 'Youtube' WHERE username = 'yyy';
```

旧库升级：`ALTER TABLE users ADD COLUMN role VARCHAR(16) NOT NULL DEFAULT 'Default';`

## 11. IRC 显示格式

- 只显示客户端用户名（**不显示 Minecraft 名字**），颜色由用户组决定：
  `[IRC] BoostingLife: 你好`（BoostingLife 为对应组颜色）
- IRC 行不会再被 `(username)` 标签处理。
- 聊天/玩家列表里的 `(username)` 也按用户组上色。
