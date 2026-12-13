# Kavi 远程站点

在 iPhone、电脑上用安卓手机里的 Kavi。站点只负责中转：网页把消息存进 D1，手机上的 Kavi 隔几秒来取，答完再写回来；文件放在 R2。
手机不用公网地址；站点在国外时，Kavi 自动走「Kavi 专用代理」去连。

> 本目录是第三版单文件 Worker，新增的是可选的 `presenceV1`，不是带模型切换和 Chat / Work 的新版站点源码。已有新版站点不要用本目录整包覆盖，应在对应版本上单独集成并验证。更新 APK 不会更新站点。

## 部署到 ChatGPT 站点（Plus 以上）

1. 在 ChatGPT 里用「站点」功能部署本目录的 `src/worker.js`，配置：
   - D1 数据库，绑定名 `DB`
   - R2 存储桶，绑定名 `FILES`
   - 网站访问权限设为「互联网上的任何人」。访问控制由设备配对负责。
2. 在 Kavi 里打开「设置 → 远程连接」，填站点地址，点「连接站点」：Kavi 自动生成密钥、认领站点，并打开远程连接。不用在站点设置里添加 Secret。部署好就马上连，免得被别人抢先认领。
3. 在 Kavi 里点「配对新设备」，iPhone 或电脑用相机扫 Kavi 显示的二维码，或打开站点输入 6 位配对码。
4. 朋友也想用（他手机上装了 Kavi）：站长在 Kavi 里点「邀请朋友」，把站点地址和邀请码发给他；他在自己的 Kavi 里填上，点「连接站点」。

## 多台手机共用

- 第一台认领的手机是站长，之后的手机要带站长给的邀请码加入（一次性、7 天有效；同一 IP 十分钟内输错 10 次先锁住）。
- 每台手机的对话、确认、配过的网页设备、文件（R2 里在「手机 id/」下面）都只属于它，别的手机和它们的网页设备看不到、动不了。
- 站长能看成员列表、把成员移出：他的密钥作废，对话、文件、设备一起删。
- 老站点（只认一台手机的版本）升级后，原来的主人自动成为站长，原来的对话、设备、文件都归他。
- 消息和文件存在站长的站点里，技术上站长能看到；邀请朋友前说清楚。配对后浏览器会保存独立设备令牌一年，可在 Kavi 端查看设备并随时撤销。

数据表会在站点第一次收到请求时自动创建。已有对话、消息和文件表不会重建或清空。

如果旧站点仍设置了 Secret `KAVI_KEY`，它会继续优先作为手机密钥，认领和换密钥接口会返回 409。删除这个 Secret 后，站点使用 D1 中保存的密钥哈希。

## 安全

- Kavi 认领站点时只把密钥的 SHA-256 写入 D1。认领后，手机 Bearer 密钥每次都与存储的哈希做常量时间比较。
- 配对令牌只存 SHA-256；浏览器 cookie 为 HttpOnly、Secure、SameSite=Strict，路径为 `/`，有效一年。每台设备有独立令牌；撤销后下一次请求立即返回 401。
- 配对码和二维码令牌 5 分钟有效、只能使用一次；新配对请求会作废旧码。同一 IP 十分钟内输错 5 次会锁定，同一个配对码累计输错 10 次会作废。
- 上传的 HTML、SVG、脚本一律按纯文本返回；网页上 Kavi 写的字先转义再排版。要确认的操作（发邮件、删东西）在网页上问；「操作其他 App」要在手机设置里单独允许远程使用。

## 接口

手机端使用 `Authorization: Bearer <密钥>`：

- `POST /api/device/claim`：首次认领；重复使用同一密钥会幂等成功。
- `POST /api/device/rekey`，JSON `{ "new_key": "…" }`：换密钥并撤销所有已配对设备。
- `POST /api/device/pair/start`：生成配对码、二维码令牌和过期时间。
- `GET /api/device/devices`：查看设备；`POST /api/device/devices/revoke`，JSON `{ "id": "…" }`：撤销设备。
- `GET /api/device/ping|poll|file`、`POST /api/device/reply|ask|cancel|upload`：手机中转接口。ping 返回版本号和功能列表。

网页配对时不需要 cookie：`POST /api/pair` 接受 JSON `{ "token": "…", "name": "…" }` 或 `{ "code": "123456", "name": "…" }`，成功后设置设备 cookie。网页的 `/api/state`、`send`、`upload`、`file`、`confirm`、`stop`、`delete` 均要求有效设备 cookie；未配对或已撤销时返回 401，页面会跳到 `/pair`。

本地调试：`npx wrangler dev --local`。无需设置 `.dev.vars`；要检查旧部署兼容性时，可在本地单独设置 `KAVI_KEY`。

## 远程待命与在线判定（可选 presenceV1）

- 仍以站点收到手机取件请求的时间为准：`0 ≤ now - lastSeen < 30 秒` 才可能在线。网页访问、测试连接、目录上报、任务结果和停止原因都不续期。近期在线只代表收到取件心跳，不代表手机已收到站点响应或任务已完成。
- 新手机在 `GET /api/device/poll` 附带正整数 `presenceSeq`，保留原 `protocol` 参数。旧站点忽略新增参数，仍靠手机提前轮询。新站点在 poll 响应增加 `presenceV1: true`，ping 的 `features` 也包含 `presenceV1`。未升级手机仍可不带序号取件。
- 协商成功且允许联网时，手机可用相同的 Bearer 凭据向 `POST /api/device/presence` 发送 `{"seq":42,"state":"paused"}`。只接受主动暂停（`paused`）、系统或策略限制（`restricted`）、明确服务退出（`stopped`）。这些是**上次报告**，不接受主动报在线，也不取走任何任务。
- 序号按手机身份严格递增，使用安全整数。迟到或重复的请求返回 `presenceAccepted:false` 和服务器高水位 `presenceSeq`，不取消息、停止或确认指令；新一轮取件需使用更高序号。旧手机无序号，无法严格排序；显式停止报告后 30 秒内，暂不接受无序取件，之后兼容回退。
- 网页 `/api/state` 保留 `device.online`、`lastSeen`，增加 `status`、`statusAt` 和 `onlineMs`。还没有心跳（`never`）、近期收到（`standby`）、逾期未确认（`stale`）与明确的停止原因分开。没有收到停机原因不能推断为断网或被系统清理。浏览器自身断网、切回网页或缓存恢复时先清除旧在线标记，再重新确认。
- 停止报告也在 30 秒后降为未确认，只把 `lastStatus` 当作历史提示。首次启动给 `owners` 增加四个可空列：`presence_seq`、`presence_at`、`presence_state` 和 `presence_request`；回退无需删列。换密钥会清空该身份的在线状态。合入前可在仓库根目录运行 `node --test remote-site/test/presence.test.mjs`（Node 22.13+，内存 SQLite，合成数据）。
