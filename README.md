# Novoline 多用户验证服务（HTTP + MariaDB）

客户端 `GuiLogin` 通过 HTTP 验证用户名、UID 和设备绑定。服务端还提供玩家名册、IRC 聊天和全局禁言。

## 1. 数据库

新库在 MariaDB 中执行 `schema.sql` 的建表语句。脚本中的示例账号仅供演示，部署时请跳过示例数据，按需创建自己的账号。

| 表 | 用途 |
|---|---|
| `users` | 保存唯一用户名、UID、首次登录绑定的 HWID、Minecraft 名称和角色 |
| `irc_messages` | 按递增的 `id` 保存频道消息 |
| `irc_mutes` | 每个被禁言账号一行，`user_id` 是主键，也是指向 `users.id` 的外键。删除账号会级联清理禁言记录 |

**旧库升级**请在启动新版服务前完成。先对照 `schema.sql` 的注释补齐 `users.hwid`、`mc_name` 和 `role` 中缺失的列，并确认已有 `irc_messages`。使用上一版表结构的库只需执行文件末尾的 `CREATE TABLE IF NOT EXISTS irc_mutes` 语句。无需清空消息或重跑示例用户的插入语句。外键要求 `users` 使用 InnoDB，`id` 为有符号的 `INT`。

## 2. 启动服务

使用 JDK 8+ 和仓库内的 `mysql-connector-j-8.0.33.jar`。在 Windows 中复制 `env.bat.example` 为 `env.bat`，按文件提示设置数据库连接信息。`env.bat` 已加入 `.gitignore`。若批处理文件中的密码包含 `%`，要写成 `%%`。

在项目目录用 cmd 执行以下命令。升级时也要重新编译，`run.bat` 仅在缺少 `AuthServer.class` 时自动编译，并在启动前加载 `env.bat`。

```bat
javac -encoding UTF-8 -cp "mysql-connector-j-8.0.33.jar" AuthServer.java
run.bat
```

在其他系统中设置相同的环境变量并编译后，可用 `java -cp ".:mysql-connector-j-8.0.33.jar" AuthServer` 启动。

## 3. 客户端

将客户端 `cc/novoline/auth/UserAuth.java` 的 `BASE_URL` 设置为服务地址。端口需与 `AuthServer.PORT` 一致，默认 8080。

`GuiLogin` 登录时可能出现的状态：
- `Please enter your username.` / `Please enter your UID.` — 输入为空
- `Username or UID is unauthorized. Contact the admins.` — 服务返回 `{"ok":false}`，或连接失败
- `Logging in` → `Success` — 验证通过

## 4. 接口

五个接口都只接受 **GET**，其他方法返回 405 和 `Allow: GET`，不触发写入。参数按 UTF-8 进行 URL 编码，每个参数最多出现一次。响应使用 JSON 和 `Cache-Control: no-store`。HEAD 返回状态和响应头，正文为空。

| 参数 | 约束 |
|---|---|
| `username`、`target` | 1–64 个 Unicode 字母、数字、下划线、点或连字符 |
| `uid`、`hwid` | 登录必填，各 1–64 个字符，不允许空白 |
| `mc` | 可选，最多 32 个字符，不允许空白。客户端传 `mc=` 等同于省略，不改动已有名册 |
| `text` | 1–512 个字符，不能全是空白 |
| `since` | 0 到 2147483647 的十进制整数，省略时为 0 |
| `muted` | 只接受小写 `true` 或 `false` |

长度按 Unicode 码点计算。超长、缺少必填值、输入含控制字符或参数重复时返回 400。处理请求失败时返回 `{"ok":false}`，不会把异常详情发给客户端。

```text
GET /auth/verify?username=<name>&uid=<uid>&hwid=<hwid>&mc=<mc>
200 {"ok":true,"role":"Default"}
200 {"ok":false,"reason":"bad_uid"}
```

账号不存在、UID 不符或设备不符时，`reason` 分别为 `no_user`、`bad_uid`、`hwid_mismatch`。

## 5. 访问控制

只允许受信任的客户端网络访问服务端口。经过代理时请启用 HTTPS，并关闭含查询参数的访问日志。登录请求的 URL 含 UID 和 HWID。

### IRC 身份限制

现有客户端发送消息时只提供用户名和内容，禁言请求也只用用户名声明操作者。服务端能核对账号是否存在、角色和禁言状态，但无法证明调用者拥有该账号。知道现有用户名的人仍可能冒名发言，知道管理员用户名的人也可能冒用管理权限。不要将这些接口直接暴露给不可信网络。彻底解决需要客户端和服务端共同引入可验证的登录会话。

## 6. 排查

- 400 请检查参数、编码和长度，尤其是登录时的 `hwid`。
- 403 请检查发送者、禁言状态和管理员权限。404 请检查接口路径或目标用户名。
- 500 请检查服务端控制台中的接口路径和异常类型，再核对数据库连接配置、表结构、数据库权限和驱动。修改配置后重启服务。

## 7. HWID（设备绑定）

客户端 `HwId.java` 使用机器信息计算 HWID，原始机器信息不会离开客户端。
服务端在同一事务内锁定账号行并验证 UID，仅当 HWID 为 NULL 或空串时才写入。并发首次登录会等待已持锁的事务，随后校验绑定结果。设备不符时不会更新玩家名册。

换机时，管理员可在数据库中清除相应账号的绑定。下次成功登录时重新绑定。

```sql
UPDATE users SET hwid = NULL WHERE username = '某用户名';
```

## 8. 玩家名册

登录时的 `mc` 保存到 `users.mc_name`。客户端 `UserRoster.java` 登录后立即刷新名册，此后每 60 秒刷新一次，在玩家列表和聊天中显示 `玩家名 (username)`。

```text
GET /auth/roster
200 {"users":[{"mc":"玩家名","username":"player","role":"Default"}]}
```

## 9. IRC 聊天与禁言

在游戏聊天框输入 `.irc 你好，这是服务器` 发送消息。服务端用 `users` 中的用户名写入消息，保留消息大小写。仍接受旧版可选参数 `mc`。不存在或正被禁言的发送者收到 403，消息不会写入。

```text
GET /irc/send?username=<name>&text=<text>
200 {"ok":true}

GET /irc/poll?since=<lastId>
200 {"messages":[{"id":1,"username":"player","role":"Default","text":"你好"}]}

GET /irc/mute?username=<actor>&target=<target>&muted=true
200 {"ok":true}

GET /irc/mute?username=<actor>&target=<target>&muted=false
200 {"ok":true}
```

- 客户端每 2 秒轮询一次。服务端按 `id` 升序返回大于 `since` 的前 50 条可见消息，在分页前排除当前被禁言账号的消息。禁言不会删除已有消息，解禁后仍在查询范围内的旧消息可再次返回。
- 禁言和解禁都要求操作者存在且角色为 `Admin`（忽略角色名首尾空格和大小写），目标必须是另一个存在的非管理员账号。操作者不存在、权限不足、操作自己或目标为管理员时返回 403。管理员指定的目标不存在时返回 404。
- `muted=true` 写入禁言记录，`muted=false` 删除记录。重复设置同一状态也返回成功。记录跨服务重启保留。账号升为管理员期间已有禁言记录不生效。


## 10. 用户组与显示颜色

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

## 12. 离线验证

在项目根目录运行以下命令。测试使用 JDK 自带的 HTTP 服务和本机回环地址上的随机端口，无需数据库、额外测试框架或外部网络。

```bat
if not exist out mkdir out
javac -encoding UTF-8 -cp "mysql-connector-j-8.0.33.jar" -d out AuthServer.java
javac -encoding UTF-8 -cp out -d out tests/AuthServerTest.java
java -cp out AuthServerTest
```

测试覆盖参数解析、长度边界、JSON 转义、禁言权限和 HTTP 方法限制。测试中的连接工厂会主动抛出 `SQLException`，用来检查错误响应是否泄露详情，因此控制台会出现预期的异常类型日志。最后应显示 `PASS`。这些测试不执行 SQL，数据库迁移、禁言持久化、轮询过滤和并发绑定仍需在真实 MariaDB 上验证。
