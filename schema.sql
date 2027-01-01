-- Novoline 多用户验证：users 表
-- 用户名 -> UID 一一对应；hwid 是首次成功登录时绑定的机器指纹
CREATE TABLE IF NOT EXISTS users (
    id       INT          NOT NULL AUTO_INCREMENT,
    username VARCHAR(64)  NOT NULL,
    uid      VARCHAR(64)  NOT NULL,
    hwid     VARCHAR(64)  NULL,
    mc_name  VARCHAR(32)  NULL,
    role     VARCHAR(16)  NOT NULL DEFAULT 'Default',
    PRIMARY KEY (id),
    UNIQUE KEY uq_users_username (username),
    UNIQUE KEY uq_users_uid (uid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 旧库（没有 hwid 列）升级用：
-- ALTER TABLE users ADD COLUMN hwid VARCHAR(64) NULL;

-- mc_name = 该用户的 Minecraft 账号名，登录时自动上报，
-- 其他客户端通过 /auth/roster 拿到后显示成 "玩家名 (username)"
-- 旧库升级：ALTER TABLE users ADD COLUMN mc_name VARCHAR(32) NULL;

-- role = 用户组：Admin / Beta / Default / Youtube（决定用户名颜色，不显示组名）
-- 旧库升级：ALTER TABLE users ADD COLUMN role VARCHAR(16) NOT NULL DEFAULT 'Default';

-- 示例用户（按需增删）
INSERT INTO users (username, uid) VALUES
    ('BoostingLife', '3381')
ON DUPLICATE KEY UPDATE uid = VALUES(uid);

-- 解绑某台机器（换电脑时清空 hwid，下次登录会重新绑定新机器）：
-- UPDATE users SET hwid = NULL WHERE username = 'BoostingLife';

-- IRC 频道消息（.irc <text>）
CREATE TABLE IF NOT EXISTS irc_messages (
    id       INT            NOT NULL AUTO_INCREMENT,
    username VARCHAR(64)    NOT NULL,
    mc_name  VARCHAR(32)    NULL,
    text     VARCHAR(512)   NOT NULL,
    ts       BIGINT         NOT NULL,
    PRIMARY KEY (id),
    KEY idx_irc_ts (ts)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- IRC 全局禁言。存在一行表示该账号已被禁言，解除时删除该行。
-- 旧库升级：先按上方注释补齐 users.role 等缺失列，再单独执行下方建表语句。
-- 无需重新导入示例用户或重建 irc_messages。users.id 必须为 INT，表使用 InnoDB。
CREATE TABLE IF NOT EXISTS irc_mutes (
    user_id INT NOT NULL,
    PRIMARY KEY (user_id),
    CONSTRAINT fk_irc_mutes_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
