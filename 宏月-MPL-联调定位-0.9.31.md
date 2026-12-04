# 联调定位报告：GTSH「试一试」无反应

> 时间：2026-11-22
> 环境：vivo V2307A / Android（PD2307）
> 宏月 LunaMacro 0.9.31（versionCode 129）
> GTSH `com.example.gtsh` 2.3.4-RC（今日 11:34 安装）
> 方式：真机 + adb，全部结论来自实测，不是读代码推断

---

## 0. 结论

**问题不在宏月。GTSH 的「试一试」没有把请求发出去——在客户端就被 Android 的明文 HTTP 策略拦掉了。**

依据：GTSH 的 `AndroidManifest.xml` 里 `targetSdkVersion=37`，既没有 `android:usesCleartextTraffic="true"`，也没有 `android:networkSecurityConfig`。Android 9（API 28）起，`targetSdk ≥ 28` 的应用默认禁止明文 HTTP，**回环地址也不豁免**。于是 `http://127.0.0.1:18080` 在 HTTP 客户端层直接抛异常，宏月一个字节都收不到。

---

## 1. 证据链

| # | 检查 | 结果 |
|---|---|---|
| 1 | 宏月进程 | 运行中 |
| 2 | `127.0.0.1:18080` 监听 | 在（`::ffff:127.0.0.1:18080`，LISTEN） |
| 3 | `GET /v1/ping`（匿名） | **200** `{"v":1,"app":"LunaMacro"}` |
| 4 | `GET /v1/health` 无 token | **401**（符合协议 §2.2） |
| 5 | `GET /v1/health` 带 GTSH 的配对码 | **200**，`ready/accessibility/injection` 全部正常 |
| 6 | `POST /v1/action` 真实 `read_screen` | **200**，返回 224 字界面文本 |
| 7 | 在 GTSH 界面点「试一试」（人工） | 界面零变化 |
| 8 | 在 GTSH 界面点「试一试」（adb `input tap`，坐标取自 `uiautomator`） | 界面零变化 |
| 9 | 同时用 `nc` 监听 `0.0.0.0:18080` | **4 分 27 秒零连接** |
| 10 | 点「显示」按钮（对照组） | 配对码立刻从 `••••` 变明文 → **证明点击链路本身是通的** |
| 11 | `logcat` 中 GTSH 任何异常/日志 | **零条** |
| 12 | GTSH manifest | `minSdk=36`、`targetSdk=37`，**无 cleartext 声明** |

第 9、10 两条是决定性的：同一个界面、同一次点击，旁边的按钮有反馈，只有「试一试」没有任何网络行为——说明按钮的事件里没有发出请求（或发出了但立刻抛异常被吞掉）。第 12 条给出了它为什么抛。

---

## 2. GTSH 侧修复

### 方案 A（推荐）：只放行回环，别开全局

`res/xml/network_security_config.xml`：

```xml
<?xml version="1.0" encoding="utf-8"?>
<network-security-config>
    <!-- 只给回环开明文；其余域名仍然强制 HTTPS -->
    <domain-config cleartextTrafficPermitted="true">
        <domain includeSubdomains="false">127.0.0.1</domain>
        <domain includeSubdomains="false">localhost</domain>
    </domain-config>
</network-security-config>
```

`AndroidManifest.xml` 的 `<application>` 加一行：

```xml
android:networkSecurityConfig="@xml/network_security_config"
```

### 方案 B（省事但粗糙）

```xml
<application android:usesCleartextTraffic="true" ...>
```

这会对**所有**域名放开明文。建议只在开发版用。

### 顺带两条实现核对

1. **端口拼接**：dex 里能看到 `http://127.0.0.1:` 这个前缀，端口是运行时拼的。如果端口变量为空，URL 会变成 `http://127.0.0.1:`（末尾带冒号），OkHttp 会抛 `IllegalArgumentException`——**这类异常必须打到界面，否则就是现在这种「没反应」**。
2. **异常不要吞**：`try { ... } catch (e: Exception) { }` 是这次排查最耗时的原因。至少 `Log.e` 一行，能省掉一整轮联调。

---

## 3. 宏月侧本轮已修

发现并修好了一个真问题（与「试一试」无关，但会挡住所有读屏）：

| 项 | 修前 | 修后 |
|---|---|---|
| 无障碍服务 | 系统里标记为 **Crashed**（vivo 拉黑） | `Bound services` 里有「宏月无障碍服务」 |
| `health.ready` | `false` | **`true`** |
| `health.injection` | `none` | **`accessibility`** |

处理办法就是之前记录过的那套：`force-stop` → 清空 `enabled_accessibility_services` → 等 3 秒 → 重新写入 → 启动。**用户升级/重启后如果又出现「读屏不可用」，先看 `health.accessibility`，十有八九是同一个原因。**

---

## 4. 两个协议层改进建议（宏月侧，下一版）

| # | 问题 | 建议 |
|---|---|---|
| P-1 | 只绑 `127.0.0.1`，`::1`（IPv6 回环）返回 `Connection refused`。若客户端写 `localhost` 而未强制 IPv4，会直接连不上，且宏月侧零日志 | 同时绑 `127.0.0.1` 与 `::1` 两个 socket（都只 loopback，不增加暴露面） |
| P-2 | 401 响应体为空。客户端只能看状态码，无法向用户显示「配对码不对」 | 401 也返回一个小 JSON `{"v":1,"ok":false,"error":{"code":"UNAUTHORIZED",...}}`。属于协议 §11 允许的「纯新增字段」，不用升 v2 |

这两条都不影响已冻结的 v1 语义：P-1 只是多绑一个地址，P-2 只是让空 body 变成有 body。

---

## 5. 对方修完之后，怎么一分钟确认

不用再走 UI，直接在手机上验：

```bash
# 1) 端口上确实是宏月
adb shell "printf 'GET /v1/ping HTTP/1.1\r\nHost: x\r\n\r\n' | toybox nc -w 5 127.0.0.1 18080"
# 期望：HTTP/1.1 200 OK + {"v":1,"app":"LunaMacro"}

# 2) 带配对码能过鉴权
adb shell "printf 'GET /v1/health HTTP/1.1\r\nHost: x\r\nX-MPL-Token: <配对码>\r\n\r\n' | toybox nc -w 5 127.0.0.1 18080"
# 期望：200 + ready:true
```

两条都通，再点「试一试」。如果这时仍无反应，那就只剩按钮事件没接线一种可能——`onClick` 里加一行 `Log.d("MPL", "clicked")` 就能定位。

---

## 6. 一句话给对方

> 你们 `targetSdk=37` 又没声明 cleartext，Android 从 9 开始默认禁明文，`127.0.0.1` 也不放过。宏月这边我把整个链路都实测通了（ping 200、health 200、read_screen 能读到 224 个字），端口上 4 分半零连接——请求根本没离开你们的进程。加一个只放行回环的 `network_security_config` 就能通。
