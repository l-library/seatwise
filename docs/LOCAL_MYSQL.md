# Seatwise 本地 MySQL 配置指南（Windows）

本指南用 **MySQL Community Server 8.4 LTS 的 Windows ZIP 包**启动个人开发实例。每位组员使用自己的数据目录和密码，默认通过 `127.0.0.1:3306` 连接。ZIP 方式无需 Docker，也无需注册 Windows 服务。团队联调仍以 [PLAN.md](../PLAN.md) 的数据库初始化与验收要求为准。

## 1. 下载并配置

1. 下载 `Windows (x86, 64-bit), ZIP Archive`。可用 `Get-FileHash -Algorithm MD5` 对照下载页的校验值。 [MySQL Community Server 8.4 下载页](https://dev.mysql.com/downloads/mysql/8.4.html?os=3)
2. 将压缩包内含有 `bin` 的目录解压到 `%LOCALAPPDATA%\Seatwise-MySQL` 下，并将解压出来的目录重命名为 `server`。确认 `%LOCALAPPDATA%\Seatwise-MySQL\server\bin\mysqld.exe` 存在。MySQL 8.4 在 Windows 上需要 Visual C++ 运行库。 [MySQL Windows 安装要求](https://dev.mysql.com/doc/refman/8.4/en/windows-installation.html)
3. 在 PowerShell 中设置路径和端口。可以用 `Get-NetTCPConnection -State Listen -LocalPort 3306 -ErrorAction SilentlyContinue` 检查端口。若 `3306` 已被其他实例占用，选一个空闲端口，例如 `3307`，并让后续连接命令使用同一端口。已有本地实例的组员可将路径和端口改为自己的配置。

```powershell
$mysqlHome = Join-Path $env:LOCALAPPDATA 'Seatwise-MySQL'
$mysqlServer = Join-Path $mysqlHome 'server'
$mysqlBin = Join-Path $mysqlServer 'bin'
$mysqlData = Join-Path $mysqlHome 'data'
$mysqlPort = 3306
$mysqlIni = Join-Path $mysqlHome 'my.ini'
```

首次配置时运行下列命令生成 `my.ini`。已有 `my.ini` 时，核对其中的 `basedir`、`datadir` 和 `port`，并沿用原来的数据目录。 [MySQL Windows 配置文件说明](https://dev.mysql.com/doc/refman/8.4/en/windows-create-option-file.html)

```powershell
$mysqlSettings = @"
[mysqld]
basedir="$($mysqlServer.Replace('\', '/'))"
datadir="$($mysqlData.Replace('\', '/'))"
port=$mysqlPort
bind-address=127.0.0.1
mysqlx=OFF
local-infile=OFF
"@
if (-not (Test-Path -LiteralPath $mysqlIni)) {
  [System.IO.File]::WriteAllText($mysqlIni, $mysqlSettings)
}
```

`server` 存放程序，`data` 存放数据库文件。两个目录和个人配置都放在仓库外。`bind-address` 将普通 MySQL 连接限制在本机，`mysqlx=OFF` 关闭本指南用不到的 X Protocol。

## 2. 首次初始化并启动

下面的初始化命令只对全新的数据目录执行一次。初始化成功后，记下输出中 `temporary password` 后面的 `root@localhost` 临时密码。 [MySQL 数据目录初始化](https://dev.mysql.com/doc/refman/8.4/en/data-directory-initialization.html)

```powershell
& "$mysqlBin\mysqld.exe" --no-defaults --initialize --console "--basedir=$mysqlServer" "--datadir=$mysqlData"
```

初始化成功后启动服务端。日常启动已有实例时，直接执行这一条命令。 [MySQL Windows 命令行启动说明](https://dev.mysql.com/doc/refman/8.4/en/windows-start-command-line.html)

```powershell
& "$mysqlBin\mysqld.exe" "--defaults-file=$mysqlIni" --console
```

看到 `ready for connections` 后，保留服务端窗口，另开一个 PowerShell 窗口。先运行第 1 节设置路径和端口的命令，再连接。首次登录使用临时密码。

```powershell
& "$mysqlBin\mysql.exe" --protocol=TCP -h 127.0.0.1 -P $mysqlPort -u root -p --connect-expired-password
```

在 `mysql>` 提示符下设置自己的密码，将示例中的占位文字替换掉。MySQL 8.4 会要求首次登录先修改临时密码。密码保存在个人密码管理器或仓库外的私有配置中。

```sql
ALTER USER 'root'@'localhost' IDENTIFIED BY '替换为你的强密码';
SELECT VERSION() AS version, @@port AS port, @@bind_address AS bind_address, 1 AS connection_ok;
```

看到 `bind_address` 为 `127.0.0.1` 且 `connection_ok` 为 `1`，说明本机实例可用。日常登录时用新密码，可从连接命令中去掉 `--connect-expired-password`。

## 3. 日常启停与连接

重启电脑后，先运行第 1 节设置路径和端口的命令，再运行第 2 节的启动命令。停库前用 `exit` 退出 `mysql>`，然后在客户端所在的 PowerShell 窗口执行下列命令并输入密码。

```powershell
& "$mysqlBin\mysqladmin.exe" --protocol=TCP -h 127.0.0.1 -P $mysqlPort -u root -p shutdown
```

| 设置项 | 值 |
|---|---|
| 主机与端口 | `127.0.0.1`、`3306`，或 `my.ini` 中自选的端口 |
| 管理账号 | `root`，用于本地初始化和排查 |
| Seatwise 库名 | `seatwise`，按第 4 节创建 |
| JDBC URL 示例 | `jdbc:mysql://127.0.0.1:3306/seatwise` |

MySQL Workbench 和命令行使用同一组主机与端口。刚初始化时只有 MySQL 系统库，连接时先留空默认库名，再用 `SELECT 1;` 检查连接。连接报错时，先看服务端窗口是否显示 `ready for connections`，再核对连接命令和 `my.ini` 的端口。

## 4. 创建 Seatwise 本地双账号

| 账号 | 用途 | 授权范围 |
|---|---|---|
| `seatwise_rw` | 后端业务数据源 | 读写业务表，读取预测结果表 |
| `seatwise_ro` | 预测与模拟数据源 | 读取指定业务视图，读写 `occupancy_prediction`、`waste_estimate`、`simulation_report` |

### 4.1 建库、建账号、导入预测结果表

在仓库根目录打开 PowerShell，按第 1 节设置 `$mysqlBin` 和 `$mysqlPort`，用 `root` 连接本机实例。

```powershell
& "$mysqlBin\mysql.exe" --default-character-set=utf8mb4 --protocol=TCP -h 127.0.0.1 -P $mysqlPort -u root -p
```

在 `mysql>` 提示符下执行以下 SQL。第一次创建时，MySQL 会为每个账号返回独立的随机密码，请分别保存到个人密码管理器。已有账号用原密码。 [MySQL CREATE USER 文档](https://dev.mysql.com/doc/refman/8.4/en/create-user.html)

```sql
CREATE DATABASE IF NOT EXISTS seatwise CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE USER IF NOT EXISTS 'seatwise_rw'@'127.0.0.1' IDENTIFIED BY RANDOM PASSWORD;
CREATE USER IF NOT EXISTS 'seatwise_ro'@'127.0.0.1' IDENTIFIED BY RANDOM PASSWORD;
USE seatwise;
```

在新建的库中执行下方 `SOURCE` 命令。若本机已经通过迁移建好了这三张表，直接进入授权。准备接入 Flyway 时，按团队的迁移流程建库，避免重复执行 V2。 [预测结果表 V2 SQL](../backend/src/main/resources/db/migration/V2__prediction_result_tables.sql)

```sql
SOURCE backend/src/main/resources/db/migration/V2__prediction_result_tables.sql
```

### 4.2 按表授权

继续用 `root` 执行授权。本地账号绑定 `127.0.0.1`，下方 SQL 对应仓库授权脚本中的三张表。 [团队部署授权 SQL](../db/init/02_prediction_grants.sql)

```sql
GRANT SELECT ON seatwise.occupancy_prediction TO 'seatwise_rw'@'127.0.0.1';
GRANT SELECT ON seatwise.waste_estimate TO 'seatwise_rw'@'127.0.0.1';
GRANT SELECT ON seatwise.simulation_report TO 'seatwise_rw'@'127.0.0.1';

GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.occupancy_prediction TO 'seatwise_ro'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.waste_estimate TO 'seatwise_ro'@'127.0.0.1';
GRANT SELECT, INSERT, UPDATE, DELETE ON seatwise.simulation_report TO 'seatwise_ro'@'127.0.0.1';
```

当前仓库可导入的是 V2 的三张预测结果表。等团队迁移建好业务表和视图后，再给 `seatwise_rw` 逐表授予业务所需权限，给 `seatwise_ro` 逐个授予业务视图的 `SELECT`。复用已有账号时，也要检查 `SHOW GRANTS`，确保写权限限定到指定表。库级写权限会一并覆盖预测结果表。 [设计文档 ADR-4](DESIGN.md) · [实施计划](../PLAN.md)

### 4.3 连接与验收

退出 `root` 后，分别用两个账号登录 `seatwise`。在 Workbench 中也使用 `127.0.0.1`、`my.ini` 中的端口，以及各自的用户名和密码。后端双数据源接入后沿用这两组凭据。密码保存在个人配置中，通过配置注入后端。

```powershell
& "$mysqlBin\mysql.exe" --protocol=TCP -h 127.0.0.1 -P $mysqlPort -u seatwise_rw -p seatwise
& "$mysqlBin\mysql.exe" --protocol=TCP -h 127.0.0.1 -P $mysqlPort -u seatwise_ro -p seatwise
```

每次登录后执行 `SELECT CURRENT_USER();` 和 `SHOW GRANTS;`，核对实际匹配的账号和权限。以下 `UPDATE` 的条件恒为假，只检查权限。 [MySQL SHOW GRANTS 文档](https://dev.mysql.com/doc/refman/8.4/en/show-grants.html)

| 检查 SQL | `seatwise_rw` | `seatwise_ro` |
|---|---|---|
| `SELECT id FROM occupancy_prediction LIMIT 1;` | 成功 | 成功 |
| `UPDATE occupancy_prediction SET probability = probability WHERE 1 = 0;` | 拒绝（1142） | 成功，影响 0 行 |

等 `booking` 表建好并授权后，用两种账号分别执行 `UPDATE booking SET id = id WHERE 1 = 0;`。业务账号应成功且影响 0 行，预测账号应收到权限拒绝（1142）。
