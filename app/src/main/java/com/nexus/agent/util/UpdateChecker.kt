package com.nexus.agent.util

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 版本更新检查（更新源走 GitHub Releases + `update.json` 声明）。
 *
 * ## 三档更新策略
 * - **experimental（实验性）**：设置页只显示红点，不打扰
 * - **recommended（推荐）**：普通弹窗，可点「稍后」
 * - **mandatory（强制）**：全屏遮罩锁死 App，必须更新才能继续用
 *
 * 档位来源优先级（高 → 低）：
 * 1. `filesDir/update_override.json` —— **本地测试用**，不用推 GitHub 就能验证强制锁屏
 * 2. 仓库 `update.json`（master 分支，多镜像）——运营侧发版时写这里
 * 3. Release body 里的 `[mandatory]` / `[experimental]` 标记 —— 临时手段
 * 4. 默认 recommended
 *
 * `update.json` 示例：
 * ```json
 * {
 *   "version": "0.7.7",
 *   "update_level": "mandatory",
 *   "notes": "修复了严重崩溃问题，请务必更新",
 *   "apk_url": ""
 * }
 * ```
 *
 * 本地强制测试（不动远端）：
 * ```bash
 * adb shell "run-as com.nexus.agent sh -c 'cat > files/update_override.json <<EOF
 * {\"version\":\"99.0.0\",\"update_level\":\"mandatory\",\"force\":true}
 * EOF'"
 * ```
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val REPO = "2581414411-blip/LunaMacro"

    /** 仓库默认分支（注意不是 main） */
    private const val BRANCH = "master"
    private const val UPDATE_JSON = "update.json"

    /**
     * 自有发布服务器（1.0.1 起）。
     *
     * **留空 = 不启用**，全部照旧走 GitHub 的 update.json + Release 列表。
     * 填上域名（如 `https://luna.example.com`，不带尾斜杠）后，它排在第一源：
     * 拿到就立刻返回，不再碰 GitHub；拿不到（404 / 超时 / 证书挂）自动降级回 GitHub，
     * 老版本用户不会因为服务器没部署好而收不到更新。
     *
     * 服务器上要放的东西（目录结构固定，改这里就要同步改服务器）：
     * ```
     * {SELF_HOST}/luna/update.json      ← 与本仓库 update.json 同构，改它即可换包/换文案/改强更
     * {SELF_HOST}/luna/LunaMacro-1.0.1.apk
     * ```
     * `update.json` 里的 `apk_url` 建议写相对路径的绝对形式（直接写本机域名），
     * 这样 AppUpdater 的镜像前缀不会去套一层用不上的代理。
     *
     * 缓存：请求自带 `?t=` 时间戳，且服务器应对 `/luna/update.json` 返回
     * `Cache-Control: no-cache`。**别开 CDN 缓存这个文件** —— 0.8.15 被镜像 CDN
     * 缓存坑过一次，情形一模一样：发了新版，App 还拿到旧清单，笃定自己是最新的。
     */
    private const val SELF_HOST = ""

    /** 自有源的公告清单路径（相对 [SELF_HOST]） */
    private const val SELF_PATH = "/luna/update.json"

    /** 强制更新状态持久化（重启后仍然锁着，直到版本号变了） */
    private const val PREFS = "luna_update"
    private const val KEY_MANDATORY = "mandatory_payload"

    /** 本地测试覆盖文件 */
    private const val OVERRIDE_FILE = "update_override.json"

    /** 更新档位 */
    enum class UpdateLevel {
        /** 实验性：只在设置页显示红点 */
        EXPERIMENTAL,

        /** 推荐：弹窗可稍后 */
        RECOMMENDED,

        /** 强制：全屏锁死，不更新不给用 */
        MANDATORY;

        companion object {
            fun of(raw: String?): UpdateLevel = when (raw?.trim()?.lowercase()) {
                "experimental", "beta", "alpha", "test" -> EXPERIMENTAL
                "mandatory", "force", "forced", "critical", "strong" -> MANDATORY
                else -> RECOMMENDED
            }

            fun label(level: UpdateLevel): String = when (level) {
                EXPERIMENTAL -> "实验性"
                RECOMMENDED -> "推荐"
                MANDATORY -> "强制"
            }
        }
    }

    /**
     * 更新信息。
     *
     * @param level 更新档位（决定 UI 形态）
     * @param force 本地测试用：true 时即使版本号没变也按「有更新」处理
     */
    data class UpdateInfo(
        val version: String,
        val apkUrl: String?,
        val notes: String,
        val apkSize: Long = 0L,
        val level: UpdateLevel = UpdateLevel.RECOMMENDED,
        val force: Boolean = false
    )

    private val client = OkHttpClient.Builder()
        // 0.8.14：15 秒太长。国内连 api.github.com / raw.githubusercontent 时，
        // 往往是「不是立刻失败，而是挂着不动」，15 秒纯干等。镜像通常 1~2 秒就有响应，
        // 缩短后不通能快速切下一个源；下载走的是另一套超时，不受影响。
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // ------------------------------------------------------------------ 主入口

    /**
     * 检查最新版本（合并三档策略）。
     *
     * @param context 传了就顺带读本地测试覆盖文件；不传则只走网络
     * @return 最新版本信息；检查失败返回 null
     */
    suspend fun checkLatest(context: Context? = null): UpdateInfo? = withContext(Dispatchers.IO) {
        // 1.0.1：自有服务器优先，且**命中即返回**。
        //
        // 为什么不跟 GitHub 并行取最大值：并行意味着每次检查都要陪 GitHub 那一侧
        // 把 connectTimeout 走满（国内 6 秒），自有服务器明明 200ms 就答了。
        // 这里改成短路——自有服务器答得上来就用它，答不上来才回到下面完整的 GitHub 逻辑。
        // 代价是「自有源漏发版」时 App 会晚发现；由服务器侧保证 update.json 不落后即可，
        // 且服务器挂了/没部署时仍会自动降级，不会卡死在空源上。
        if (SELF_HOST.isNotBlank()) {
            val self = fetchSelfDeclaration()
            if (self?.version != null) {
                var info = UpdateInfo(
                    version = self.version,
                    apkUrl = self.apkUrl,
                    notes = self.notes.orEmpty(),
                    apkSize = 0L,
                    level = self.level,
                    force = self.force
                )
                context?.let { readLocalOverride(it) }?.let { local ->
                    info = info.copy(
                        version = local.version?.takeIf { it.isNotBlank() } ?: info.version,
                        level = local.level,
                        notes = local.notes ?: info.notes,
                        apkUrl = local.apkUrl ?: info.apkUrl,
                        force = local.force
                    )
                    Log.w(TAG, "自有源 + 本地覆盖：level=${local.level} force=${local.force}")
                }
                Log.i(TAG, "更新清单取自自有服务器：v${info.version}")
                return@withContext info
            }
        }

        // 0.8.17：两个源**并行**拉，不再「update.json 够用就跳过 Release 列表」。
        //
        // 0.8.15 为了提速加了「跳过」逻辑，结果被镜像 CDN 缓存坑了：发版后几分钟内
        // gh-proxy / ghfast 仍返回上一版 update.json（实测 0.8.16 已发布，两个镜像还回 0.8.15，
        // 而且带 ?t= 时间戳也绕不过 —— 它们按路径缓存），偏偏 0.8.15 又不去看 Release 列表，
        // 于是 App 笃定「已是最新」，新发版等于白做。
        //
        // 现在两个源并行请求（总耗时 ≈ 较慢那一个，不是相加），版本号取两者最大值，
        // 任何一边缓存陈旧都有另一边兜底。
        val (declaration, release) = coroutineScope {
            val d = async {
                try {
                    fetchUpdateJson()
                } catch (e: Throwable) {
                    Log.w(TAG, "拉取 update.json 失败：${e.message}")
                    null
                }
            }
            val r = async {
                try {
                    fetchLatestRelease()
                } catch (e: Throwable) {
                    Log.e(TAG, "拉取 Release 失败", e)
                    null
                }
            }
            d.await() to r.await()
        }

        val base = release ?: declaration?.let {
            // 没有 Release 但 update.json 自己带了下载地址，也能用
            UpdateInfo(
                version = it.version ?: return@let null,
                apkUrl = it.apkUrl,
                notes = it.notes.orEmpty(),
                level = it.level
            )
        }

        if (base == null) {
            Log.w(TAG, "既没有版本 Release，也没有可用的 update.json")
            return@withContext null
        }

        // 仓库 update.json 声明优先于 Release body 标记。
        //
        // 0.8.14：以前只在「版本号完全相等」时才用 update.json——一旦 Release 列表判断出错
        // （alpha9 排在 alpha11 前面就是这么出的事），update.json 里写的正确版本会被整个丢弃，
        // 形成「发布方说 alpha11、App 坚持 alpha9」的死局。现在改成：
        //  - 同版本 → 用 update.json 的档位/说明/地址覆盖；
        //  - update.json 指向**更新**的版本 → 直接采用它（它自带 apkUrl 才采纳）。
        var merged = base
        if (declaration != null && !declaration.version.isNullOrBlank()) {
            val dv = declaration.version
            when {
                dv == base.version -> {
                    merged = base.copy(
                        level = declaration.level,
                        notes = declaration.notes ?: base.notes,
                        apkUrl = declaration.apkUrl ?: base.apkUrl
                    )
                    Log.i(TAG, "update.json 覆盖档位：${declaration.level}（v${base.version}）")
                }
                isNewer(dv, base.version) && !declaration.apkUrl.isNullOrBlank() -> {
                    merged = UpdateInfo(
                        version = dv,
                        apkUrl = declaration.apkUrl,
                        notes = declaration.notes ?: base.notes,
                        apkSize = 0L,
                        level = declaration.level
                    )
                    Log.i(TAG, "update.json 指向更新的版本 $dv（Release 列表最大是 ${base.version}），采用 update.json")
                }
                // 0.8.17：这是「镜像缓存陈旧」的正常形态——update.json 落后于 Release。
                // 以 Release 为准（它来自 API，不吃 CDN 缓存），只打一行日志方便排查。
                isNewer(base.version, dv) ->
                    Log.i(TAG, "update.json 落后（v$dv），以 Release v${base.version} 为准")
            }
        }

        // 本地测试覆盖（最高优先级）
        val local = context?.let { readLocalOverride(it) }
        if (local != null) {
            merged = merged.copy(
                version = local.version?.takeIf { it.isNotBlank() } ?: merged.version,
                level = local.level,
                notes = local.notes ?: merged.notes,
                apkUrl = local.apkUrl ?: merged.apkUrl,
                force = local.force
            )
            Log.w(TAG, "使用本地 update_override.json：level=${local.level} force=${local.force}")
        }

        merged
    }

    // ------------------------------------------------------------------ 数据源

    /** 从 Release 列表取最新版本（跳过 models 等非 v* tag） */
    private fun fetchLatestRelease(): UpdateInfo? {
        // 0.8.17：Release 列表也走镜像。
        // 实测 gh-proxy.com 能代理 api.github.com（1.2 秒拿到未缓存的 tag；
        // ghfast / ghproxy.net 对 API 一律 403），而 API 响应**不吃 CDN 缓存** ——
        // 它是目前唯一能立刻反映「刚发的新版」的快速通道，正好补上 update.json 缓存滞后的洞。
        val sources = listOf(
            "https://gh-proxy.com/https://api.github.com/repos/$REPO/releases?per_page=10",
            "https://api.github.com/repos/$REPO/releases?per_page=10"
        )
        for (url in sources) {
            val info = try {
                fetchReleaseList(url)
            } catch (e: Throwable) {
                Log.d(TAG, "Release 列表拉取失败 $url：${e.message}")
                null
            }
            if (info != null) return info
        }
        return null
    }

    private fun fetchReleaseList(url: String): UpdateInfo? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "LunaMacro-Android")
            .header("Accept", "application/vnd.github+json")
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "检查更新 HTTP ${resp.code}")
                return null
            }
            val body = resp.body?.string() ?: return null
            val releases = JSONArray(body)

            // 0.8.14：**不能取第一条就返回**。
            //
            // GitHub 的 releases 列表是按 tag 名字符串排的，不是按时间：
            //   "v0.8.13-alpha9" > "v0.8.13-alpha8" > … > "v0.8.13-alpha2" > "v0.8.13-alpha11" > "v0.8.13-alpha10"
            // 因为字符串比较时 '9' > '2' > '1'。于是 alpha10/alpha11 发布得再晚，
            // 也会被排在 alpha2 后面 —— 取第一条永远拿到 alpha9。
            // 客户端表现就是「更新到 alpha9 之后再也没提示过」。0.8.13-alpha10/11 就是这么丢的。
            //
            // 正确做法：遍历全部，用 isNewer 逐个比，取真正的最大版本
            // （isNewer 会把预发布后缀里的数字按数值比，alpha10 > alpha9）。
            var best: UpdateInfo? = null
            for (i in 0 until releases.length()) {
                val obj = releases.getJSONObject(i)
                val tag = obj.optString("tag_name")
                if (!tag.startsWith("v")) continue  // 跳过 models
                if (obj.optBoolean("draft", false)) continue

                var apkUrl: String? = null
                var apkSize = 0L
                obj.optJSONArray("assets")?.let { assets ->
                    for (j in 0 until assets.length()) {
                        val a = assets.getJSONObject(j)
                        if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url").takeIf { it.isNotBlank() }
                            apkSize = a.optLong("size", 0L)
                            break
                        }
                    }
                }
                if (apkUrl == null) continue  // 没有安装包的 Release 不能用来更新

                val notes = obj.optString("body")
                val info = UpdateInfo(
                    version = tag.removePrefix("v"),
                    apkUrl = apkUrl,
                    notes = notes,
                    apkSize = apkSize,
                    level = parseLevelFromBody(notes)
                )
                if (best == null || isNewer(info.version, best.version)) {
                    best = info
                }
            }
            if (best != null) {
                Log.i(TAG, "Release 列表里最大版本 = ${best.version}（共 ${releases.length()} 条）")
            }
            return best
        }
    }

    /** Release body 里写 `[mandatory]` / `[experimental]` 也能定档 */
    private fun parseLevelFromBody(body: String?): UpdateLevel {
        val b = body.orEmpty().lowercase()
        return when {
            b.contains("[mandatory]") || b.contains("【强制】") -> UpdateLevel.MANDATORY
            b.contains("[experimental]") || b.contains("【实验】") -> UpdateLevel.EXPERIMENTAL
            else -> UpdateLevel.RECOMMENDED
        }
    }

    /** update.json 声明 */
    private data class Declaration(
        val version: String?,
        val level: UpdateLevel,
        val notes: String?,
        val apkUrl: String?,
        val force: Boolean
    )

    /** 多源拉 update.json：自有服务器 → 镜像 → raw 兜底 */
    private fun fetchUpdateJson(): Declaration? {
        // 1.0.1：自有服务器排最前。命中就返回，不再往下试 —— 这是「把更新通道搬过来」
        // 的意义所在，不是再加一个候选。带 ?t= 破缓存，服务器还应有 no-cache 头兜底。
        // 注意：checkLatest 里已经先试过一次自有源，走到这里通常意味着那次没拿到版本号。
        fetchSelfDeclaration()?.let { return it }

        // 0.8.14：**镜像优先**。
        // 以前 api.github.com 排第一，而国内它经常不报错、只是挂着不动 ——
        // 每次都白等一个 connectTimeout 才轮到镜像。update.json 才 1KB 左右，
        // 走镜像（ghfast / gh-proxy）通常 1 秒内拿到，没必要先碰官方 API。
        // 顺序是按实测延迟排的（1KB 清单，2026-11-06）：
        //   gh-proxy.com  2.0s
        //   ghfast.top    4.6s（首次要回源，比 gh-proxy 慢，别放第一）
        //   ghproxy.net   备用
        val sources = listOf(
            "https://gh-proxy.com/https://raw.githubusercontent.com/$REPO/$BRANCH/$UPDATE_JSON" to false,
            "https://ghfast.top/https://raw.githubusercontent.com/$REPO/$BRANCH/$UPDATE_JSON" to false,
            "https://ghproxy.net/https://raw.githubusercontent.com/$REPO/$BRANCH/$UPDATE_JSON" to false,
            "https://raw.githubusercontent.com/$REPO/$BRANCH/$UPDATE_JSON" to false,
            // 官方 API 放最后：能连上时最权威（不吃 CDN 缓存），但国内慢
            "https://api.github.com/repos/$REPO/contents/$UPDATE_JSON?ref=$BRANCH" to true
        )
        for ((url, isApi) in sources) {
            try {
                val builder = Request.Builder()
                    .url(url)
                    .header("User-Agent", "LunaMacro-Android")
                if (isApi) builder.header("Accept", "application/vnd.github.raw")
                client.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.d(TAG, "update.json ${resp.code} @ $url")
                        return@use
                    }
                    val text = resp.body?.string().orEmpty()
                    if (!text.trimStart().startsWith("{")) return@use
                    return parseDeclaration(text)
                }
            } catch (e: Throwable) {
                Log.d(TAG, "update.json 拉取失败 $url：${e.message}")
            }
        }
        return null
    }

    /**
     * 自有服务器的 update.json。
     *
     * 失败一律返回 null 并把原因写进日志，**不抛异常**：调用方靠 null 判断「降级」，
     * 让服务器的问题只表现为「慢一点、走回 GitHub」，而不是更新检查整个失败。
     */
    private fun fetchSelfDeclaration(): Declaration? {
        if (SELF_HOST.isBlank()) return null
        val url = "$SELF_HOST$SELF_PATH?t=${System.currentTimeMillis()}"
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "LunaMacro-Android")
                .header("Cache-Control", "no-cache")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "自有服务器 update.json ${resp.code}，降级到 GitHub")
                    return null
                }
                val text = resp.body?.string().orEmpty()
                if (!text.trimStart().startsWith("{")) {
                    Log.w(TAG, "自有服务器 update.json 不是 JSON，降级到 GitHub")
                    return null
                }
                parseDeclaration(text)?.also {
                    Log.i(TAG, "自有服务器清单：v${it.version ?: "?"} level=${it.level}")
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "自有服务器不可用（${e.message}），降级到 GitHub")
            null
        }
    }

    private fun parseDeclaration(json: String): Declaration? = try {
        val o = JSONObject(json)
        Declaration(
            version = o.optString("version").takeIf { it.isNotBlank() },
            level = UpdateLevel.of(o.optString("update_level")),
            notes = o.optString("notes").takeIf { it.isNotBlank() },
            apkUrl = o.optString("apk_url").takeIf { it.isNotBlank() },
            force = o.optBoolean("force", false)
        )
    } catch (e: Throwable) {
        Log.w(TAG, "update.json 解析失败：${e.message}")
        null
    }

    /** 本地测试覆盖文件（filesDir 或 外部私有目录 下的 update_override.json） */
    private fun readLocalOverride(context: Context): Declaration? {
        val candidates = listOfNotNull(
            File(context.filesDir, OVERRIDE_FILE),
            context.getExternalFilesDir(null)?.let { File(it, OVERRIDE_FILE) }
        )
        val f = candidates.firstOrNull { it.isFile } ?: return null
        return try {
            parseDeclaration(f.readText(Charsets.UTF_8))
        } catch (e: Throwable) {
            Log.w(TAG, "读取本地覆盖失败：${e.message}")
            null
        }
    }

    // ------------------------------------------------------------------ 强制更新持久化

    /**
     * 上次记录下来的强制更新（重启后立刻锁屏，不用等网络）。
     *
     * @return 未完成强制更新时返回；已完成（版本号追平）返回 null
     */
    fun pendingMandatory(context: Context): UpdateInfo? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_MANDATORY, null) ?: return null
        return try {
            val o = JSONObject(raw)
            val version = o.optString("version")
            val current = currentVersion(context)
            if (version.isBlank() || !isNewer(version, current)) {
                clearMandatory(context)
                return null
            }
            UpdateInfo(
                version = version,
                apkUrl = o.optString("apk_url").takeIf { it.isNotBlank() },
                notes = o.optString("notes"),
                apkSize = o.optLong("apk_size", 0L),
                level = UpdateLevel.MANDATORY
            )
        } catch (e: Throwable) {
            null
        }
    }

    /** 记住「必须更新」，重启后继续锁 */
    fun rememberMandatory(context: Context, info: UpdateInfo) {
        val json = JSONObject().apply {
            put("version", info.version)
            put("apk_url", info.apkUrl ?: "")
            put("notes", info.notes)
            put("apk_size", info.apkSize)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MANDATORY, json.toString())
            .apply()
        Log.i(TAG, "已记录强制更新 v${info.version}")
    }

    /** 清除强制更新标记（更新完成或用户已是最新） */
    fun clearMandatory(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_MANDATORY)
            .apply()
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 版本比较：remote 是否比 current 新。**全项目唯一实现**，UI 层不许再写第二份。
     *
     * 三段式：先比点分数字段，数字全等时再看预发布后缀。
     *
     * 为什么必须处理后缀：0.8.0-alpha1 这种版本号，旧实现把 `0-alpha1` 当成
     * `toIntOrNull()` = null → 0，于是 `0.8.0-alpha2` 和 `0.8.0-alpha1` 都解析成
     * `[0, 8, 0]` 被判成**相等** —— 结果就是「装了 alpha1，检查更新永远说已是最新」。
     * 之前 UI 层和本类各有一份实现，只修了 UI 那份，于是这条链路继续踩坑。
     *
     * 规则：正式版 > 同号预发布版；预发布之间比「前缀 + 序号」（alpha1 < alpha2 < beta1）。
     */
    fun isNewer(remote: String, current: String): Boolean {
        val (r, rPre) = splitVersion(remote)
        val (c, cPre) = splitVersion(current)
        for (i in 0 until maxOf(r.size, c.size)) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return when {
            rPre == null && cPre == null -> false
            rPre == null -> true   // remote 是正式版、current 是预发布 → 该更新
            cPre == null -> false  // remote 是预发布、current 是正式 → 不新
            else -> comparePrerelease(rPre, cPre) > 0
        }
    }

    /** 拆成（数字段, 预发布后缀），后缀为 null 表示正式版 */
    private fun splitVersion(v: String): Pair<List<Int>, String?> {
        val trimmed = v.trim().removePrefix("v").removePrefix("V")
        val sep = trimmed.indexOfFirst { it == '-' || it == '+' }
        val core = if (sep >= 0) trimmed.substring(0, sep) else trimmed
        val pre = if (sep >= 0) trimmed.substring(sep + 1).ifBlank { null } else null
        return core.split(".").map { it.toIntOrNull() ?: 0 } to pre
    }

    /** alpha1 < alpha2 < beta1：前缀按字典序，序号按数字 */
    private fun comparePrerelease(a: String, b: String): Int {
        val ap = a.takeWhile { !it.isDigit() }
        val bp = b.takeWhile { !it.isDigit() }
        if (ap != bp) return ap.compareTo(bp)
        val an = a.dropWhile { !it.isDigit() }.toIntOrNull() ?: 0
        val bn = b.dropWhile { !it.isDigit() }.toIntOrNull() ?: 0
        return an.compareTo(bn)
    }

    /** 当前安装版本名 */
    fun currentVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
    } catch (e: Throwable) {
        "0.0.0"
    }

    /** Releases 页面地址（无 APK 时兜底） */
    fun releasesPageUrl(): String = "https://github.com/$REPO/releases"
}
