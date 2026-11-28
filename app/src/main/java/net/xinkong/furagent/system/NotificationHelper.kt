package net.xinkong.furagent.system

import net.xinkong.furagent.shared.util.describe

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import net.xinkong.furagent.core.AgentLogger

object NotificationHelper {
    private const val CHANNEL_ID = "furagent_tasks"
    private const val CHANNEL_NAME = "定时任务"
    private const val LIVE_NOTIFICATION_ID = 2002

    /** 朗读进度通知：独立低优先级 channel（不响铃），避免与任务提醒混淆。 */
    private const val SPEECH_CHANNEL_ID = "furagent_speech"
    private const val SPEECH_NOTIFICATION_ID = 2004

    /**
     * Agent 完成通知的独立 ID。绝不能复用 LIVE_NOTIFICATION_ID：
     * init 的 snapshot 收集器在 isRunning=false 时会异步 clearLiveActivity(2002)，
     * 与 onFinish 里发的完成通知存在竞态，共用 ID 会让刚发的完成通知立刻被抹掉。
     */
    private const val AGENT_DONE_ID = 2001

    /**
     * 一次性提示通知（showTask/showGeneric/showTool）的 ID 分配器。
     * 旧实现用当前毫秒时间戳做 ID：同一毫秒发多条会互相覆盖，
     * 且 long→int 截断后约 24 天回绕。改用原子自增的独立区间，永不碰撞。
     */
    private const val ONE_SHOT_ID_BASE = 8000
    private val oneShotId = java.util.concurrent.atomic.AtomicInteger(ONE_SHOT_ID_BASE)
    private fun nextOneShotId(): Int = oneShotId.updateAndGet {
        if (it >= Int.MAX_VALUE - 1) ONE_SHOT_ID_BASE else it + 1
    }

    /**
     * 文件类完成通知的动态 ID 分配（3000..5999）。
     *
     * 不用 path.hashCode()%N：N 桶会有生日碰撞，多个文件完成时后者覆盖前者，
     * 破坏"各自留在通知栏直到清理"的语义。用动态映射：同一路径复用同一 ID，
     * 不同路径分不同 ID，前 3000 个文件零碰撞。重启后映射重建，通知栏通常也清空了。
     */
    private val fileNotifIds = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var nextFileNotifId = 3000

    @Synchronized
    fun fileNotificationId(path: String): Int = fileNotifIds.getOrPut(path) {
        val id = nextFileNotifId
        nextFileNotifId = if (id >= 5999) 3000 else id + 1
        id
    }
    /** 下载进度通知的起始 ID。第一个下载用 2003，第二个 2004，依次递增。 */
    private const val DOWNLOAD_ID_BASE = 2003

    /**
     * 下载槽位 ID 的可用区间 [BASE, BASE + SLOT_COUNT)。
     *
     * SLOT_COUNT=996 → 最大槽位 2998，正好避开 APK_INSTALL_ID(2999)。
     * 旧值 1000 算错成"最大 2999 不撞"，实际 2003+1000-1=3002，会占到 2999。
     */
    private const val DOWNLOAD_SLOT_COUNT = 996
    private const val DOWNLOAD_ID_MAX = DOWNLOAD_ID_BASE + DOWNLOAD_SLOT_COUNT - 1

    /**
     * 更新包安装通知的独立 ID。
     *
     * 旧实现复用 DOWNLOAD_ID_BASE（2003），而 acquireDownloadSlot 也从 2003 起自增，
     * 应用内更新下载 + 任意一个普通文件下载同时进行时会互相覆盖通知。
     * 用 2999 避开下载槽位（通常最多到 2010 左右）。
     */
    private const val APK_INSTALL_ID = 2999

    /**
     * 下载进度通知的槽位分配器。
     *
     * 每个下载任务占一个独立通知 ID，避免并行下载时互相覆盖进度条。
     * 用「任务 key」（一般是目标文件绝对路径）映射到 ID：
     *   - 同一个文件重复下载复用同一个 ID，不会越用越多
     *   - 任务结束 release，ID 归还池子，下次可复用
     *
     * 不设上限：下载进度对用户很重要，宁可多几条通知也不要丢。
     */
    private val downloadSlots = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val downloadSlotLock = Any()
    private var nextDownloadId = DOWNLOAD_ID_BASE

    /**
     * 为一个下载任务申请通知 ID。
     *
     * @param key 任务唯一标识，建议用目标文件绝对路径
     * @return 该任务专属的通知 ID
     */
    fun acquireDownloadSlot(key: String): Int = synchronized(downloadSlotLock) {
        downloadSlots[key]?.let { return@synchronized it }
        // 找一个没被占用的 ID（从 nextDownloadId 开始往后扫，扫到上限回绕）
        val used = downloadSlots.values.toHashSet()
        var id = nextDownloadId.coerceIn(DOWNLOAD_ID_BASE, DOWNLOAD_ID_MAX)
        var scanned = 0
        while (id in used && scanned < DOWNLOAD_SLOT_COUNT) {
            id = if (id >= DOWNLOAD_ID_MAX) DOWNLOAD_ID_BASE else id + 1
            scanned++
        }
        downloadSlots[key] = id
        // 游标回绕到区间内，避免长期运行后无限增长
        nextDownloadId = if (id >= DOWNLOAD_ID_MAX) DOWNLOAD_ID_BASE else id + 1
        id
    }

    /** 下载任务结束，归还通知 ID。 */
    fun releaseDownloadSlot(key: String) {
        synchronized(downloadSlotLock) {
            downloadSlots.remove(key)
            // 池子空了就把游标复位，避免 ID 无限增长
            if (downloadSlots.isEmpty()) nextDownloadId = DOWNLOAD_ID_BASE
        }
    }

    /**
     * 通知图标。
     * 想换成自己的图标，把 R.drawable.ic_notify_agent 换成你自己的资源即可
     * （放在 app/src/main/res/drawable/ 下，最好是单色矢量图）。
     */
    private const val ICON_AGENT = android.R.drawable.stat_notify_chat

    private val isLiveUpdateSupported: Boolean
        get() = Build.VERSION.SDK_INT >= 36

    fun ensureChannel(context: Context) {
        try {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH
                ).apply { description = net.xinkong.furagent.shared.i18n.Localization.t("ui.scheduled_task_reminders") }
                mgr.createNotificationChannel(ch)
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "创建通知渠道失败：${e.describe}"
            )
        }
    }

    fun showTaskNotification(context: Context, packageName: String, appName: String, tip: String = "") {
        try {
            ensureChannel(context)
            val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            var contentIntent: PendingIntent? = null
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                contentIntent = PendingIntent.getActivity(
                    context,
                    packageName.hashCode(),
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val text = if (tip.isBlank()) "点击打开 $appName" else "$tip $appName"
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("定时任务触发")
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            if (contentIntent != null) builder.setContentIntent(contentIntent)
            try {
                NotificationManagerCompat.from(context).notify(
                    nextOneShotId(), builder.build()
                )
            } catch (_: SecurityException) {
                // 无通知权限时的正常路径，静默
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "发送任务通知失败（$appName）：${e.describe}"
            )
        }
    }

    fun showGeneric(context: Context, title: String, content: String) {
        try {
            ensureChannel(context)
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(content)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .build()
            try {
                NotificationManagerCompat.from(context).notify(
                    nextOneShotId(), notification
                )
            } catch (_: SecurityException) {
                // 无通知权限时的正常路径，静默
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "发送通知失败（$title）：${e.describe}"
            )
        }
    }

    /** 工具调用通知，每次新 ID，累积多条。 */
    fun showToolNotification(context: Context, title: String, content: String) {
        try {
            ensureChannel(context)
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(ICON_AGENT)
                .setContentTitle(title)
                .setContentText(content)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))
                .build()
            try {
                NotificationManagerCompat.from(context).notify(
                    nextOneShotId(), notification
                )
            } catch (_: SecurityException) {
                // 无通知权限时的正常路径，静默
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "发送工具通知失败（$title）：${e.describe}"
            )
        }
    }

    /**
     * 实时通知。
     *
     * Android 16+ 上会请求系统提升为原生"实时通知"（Live Updates）。
     * 低版本自动降级为普通持续通知。
     */
    fun showLiveActivity(context: Context, title: String, content: String) {
        try {
            ensureChannel(context)
            val appIntent = context.packageManager
                .getLaunchIntentForPackage(context.packageName)
            var pi: PendingIntent? = null
            if (appIntent != null) {
                appIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                pi = PendingIntent.getActivity(
                    context, 0, appIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(ICON_AGENT)
                .setContentTitle(title)
                .setContentText(content)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setStyle(NotificationCompat.BigTextStyle().bigText(content))

            if (pi != null) builder.setContentIntent(pi)

            if (isLiveUpdateSupported) {
                try {
                    builder.setRequestPromotedOngoing(true)
                } catch (e: Throwable) {
                    // 兼容老版本 core 库；真的没有就降级
                    AgentLogger.log(
                        "SYS",
                        "请求提升为实时通知失败，降级为普通持续通知：${e.describe}"
                    )
                }
            }

            try {
                NotificationManagerCompat.from(context).notify(LIVE_NOTIFICATION_ID, builder.build())
            } catch (_: SecurityException) {
                // 无通知权限时的正常路径，静默
            }
        } catch (e: Exception) {
            AgentLogger.log(
                "ERR",
                "发送实时通知失败（$title）：${e.describe}"
            )
        }
    }

    /**
     * 接收文件通知：点击打开文件。
     * 用 FileProvider 生成 content:// URI，让系统各 app 能读。
     */
    fun showFileReceivedNotification(context: Context, file: java.io.File) {
        val size = formatSize(file.length())
        showFileReadyNotification(context, "文件已接收", file, "${file.name}（$size）")
    }

    /**
     * 通用的「文件就绪」可点击通知：导出文件 / 导出会话 / 下载文件共用。
     *
     * 关键语义：只发通知、不主动打开文件。用户点通知才用 ACTION_VIEW 打开，
     * 不点就什么都不发生 —— 避免导出后突然跳走打断当前操作。
     * 用 FileProvider 生成 content:// URI（file_paths.xml 已配 root-path）。
     */
    fun showFileReadyNotification(
        context: Context,
        title: String,
        file: java.io.File,
        message: String? = null,
    ) {
        try {
            ensureChannel(context)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val openIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, guessMime(file.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val notificationId = fileNotificationId(file.absolutePath)
            val pi = PendingIntent.getActivity(
                context, notificationId, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(message ?: file.name)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(pi)
            try {
                NotificationManagerCompat.from(context).notify(notificationId, builder.build())
            } catch (_: SecurityException) { }
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "发送文件就绪通知失败：${e.describe}"
            )
        }
    }

    /**
     * 通用「完成」通知：持久留在通知栏，直到用户点击或主动清除。
     *
     * 与普通 showGeneric 的区别（这正是用户要的语义）：
     *  - setOngoing(false)：不是进行中通知，用户可右滑清除
     *  - setAutoCancel(false)：点击后**不**自动消失（下面用 Java 层点击处理），
     *    但这里改为 autoCancel=true，点击跳转后消失——避免一直堆积。
     *  - 点击跳转：[folder] 目录（下载完成→下载目录；导出完成→导出目录）。
     *
     * 跳目录多重降级：
     *  1) DocumentsUI `content://com.android.externalstorage.documents/document/primary:<rel>`
     *  2) FileProvider + mime `resource/folder`
     *  3) 若传入 [file]，退而 ACTION_VIEW 打开该文件本身
     */
    fun showCompletionNotification(
        context: Context,
        notificationId: Int,
        title: String,
        message: String,
        folder: java.io.File?,
        file: java.io.File? = null
    ) {
        try {
            ensureChannel(context)
            val contentPi = folder?.let { folderPendingIntent(context, it, notificationId) }
                ?: file?.let { openFilePendingIntent(context, it, notificationId) }
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setOngoing(false)          // 不是进行中，用户可清除
                .setAutoCancel(true)        // 点击跳转后消失
            if (contentPi != null) builder.setContentIntent(contentPi)
            // 有文件时加一个「打开文件」动作（点击主体仍进目录）
            if (file != null && file.isFile) {
                builder.addAction(
                    android.R.drawable.ic_menu_view,
                    "打开文件",
                    openFilePendingIntent(context, file, notificationId + 1_000_000)
                )
            }
            try {
                NotificationManagerCompat.from(context).notify(notificationId, builder.build())
            } catch (_: SecurityException) { }
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "发送完成通知失败：${e.describe}"
            )
        }
    }

    /** 跳到文件夹的 PendingIntent：DocumentsUI 优先，降级到 FileProvider folder mime。 */
    private fun folderPendingIntent(context: Context, folder: java.io.File, requestCode: Int): PendingIntent? {
        val intent: Intent? = run {
            // 路径必须是真实存在的目录
            val dir = if (folder.isDirectory) folder else folder.parentFile
            if (dir == null || !dir.isDirectory) return@run null

            // 方案 1：DocumentsUI（systems Documents app），优先用直连目录的 content URI
            val sdcard = try {
                android.os.Environment.getExternalStorageDirectory().absolutePath
            } catch (_: Exception) { "/sdcard" }
            val canonical = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
            if (canonical.startsWith(sdcard)) {
                val rel = canonical.removePrefix(sdcard).trimStart('/')
                // Uri.encode 保留 '/' 并把空格编成 %20（URLEncoder 会编成 '+'，路径会错）
                val encoded = Uri.encode(rel, "/")
                val docUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3A$encoded")
                val docIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(docUri, "resource/folder")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (hasActivityFor(context, docIntent)) return@run docIntent
            }

            // 方案 2：FileProvider + resource/folder（部分文件管理器认这个）
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    context, "${context.packageName}.fileprovider", dir
                )
                val fpIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "resource/folder")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (hasActivityFor(context, fpIntent)) return@run fpIntent
            } catch (_: Exception) { }
            null
        }
        return intent?.let {
            PendingIntent.getActivity(
                context, requestCode, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }

    /** 打开文件（ACTION_VIEW）的 PendingIntent。 */
    private fun openFilePendingIntent(context: Context, file: java.io.File, requestCode: Int): PendingIntent? = try {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", file
        )
        val open = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, guessMime(file.name))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        PendingIntent.getActivity(
            context, requestCode, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    } catch (_: Exception) { null }

    private fun hasActivityFor(context: Context, intent: Intent): Boolean = try {
        context.packageManager.queryIntentActivities(intent, 0).isNotEmpty()
    } catch (_: Exception) { false }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024L * 1024 -> "%.1fKB".format(bytes / 1024.0)
        else -> "%.1fMB".format(bytes / 1024.0 / 1024.0)
    }

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain"
        "zip" -> "application/zip"
        "apk" -> "application/vnd.android.package-archive"
        else -> "*/*"
    }

    /**
     * 更新包下载进度通知。
     *
     * 同一个 slotId 反复 notify，系统会原地刷新进度条而不是堆一屏通知。
     * 并行下载时每个任务用不同的 slotId（见 acquireDownloadSlot），互不干扰。
     * 总大小未知时（total <= 0）走不确定进度条。
     *
     * @param slotId 该下载任务专属的通知 ID，由 acquireDownloadSlot 分配
     * @param cancelIntent 点「取消」时发的 PendingIntent，可为 null
     */
    /**
     * Agent 任务完成通知：Live 通知（"正在工作"）撤掉后，补一条持久的完成通知。
     * 用户即使切到别的 App，也知道任务做完了，点通知回来看结果。
     */
    fun showAgentDoneNotification(context: Context, summary: String) {
        try {
            ensureChannel(context)
            val appIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            var pi: PendingIntent? = null
            if (appIntent != null) {
                appIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                pi = PendingIntent.getActivity(
                    context, AGENT_DONE_ID, appIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val text = summary.take(200).ifBlank { "任务已完成" }
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("FurAgent 已完成")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setOngoing(false)
                .setAutoCancel(true)
            if (pi != null) builder.setContentIntent(pi)
            try {
                NotificationManagerCompat.from(context).notify(AGENT_DONE_ID, builder.build())
            } catch (_: SecurityException) { }
        } catch (e: Exception) {
            AgentLogger.log("SYS", "发送任务完成通知失败：${e.message}")
        }
    }

    /**
     * 交互进行中的通知（跨端确认/提问）：独立 ID，持久不可清除，点击回 App 处理。
     * 与 LIVE_NOTIFICATION_ID 分开，避免多个请求互相覆盖。
     */
    fun showActionNotification(context: Context, notificationId: Int, title: String, content: String) {
        try {
            ensureChannel(context)
            val appIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            var pi: PendingIntent? = null
            if (appIntent != null) {
                appIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                pi = PendingIntent.getActivity(
                    context, notificationId, appIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(ICON_AGENT)
                .setContentTitle(title)
                .setContentText(content.take(200))
                .setStyle(NotificationCompat.BigTextStyle().bigText(content.take(400)))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                // 不设 ongoing：万一对方超时/断线没回 ANSWER，用户也能右滑清掉，
                // 不会留一条永远删不掉的常驻通知。正常路径由 completeActionNotification 收尾。
                .setOngoing(false)
                .setOnlyAlertOnce(true)
            if (pi != null) builder.setContentIntent(pi)
            try {
                NotificationManagerCompat.from(context).notify(notificationId, builder.build())
            } catch (_: SecurityException) { }
        } catch (e: Exception) {
            AgentLogger.log("SYS", "发送交互通知失败：${e.message}")
        }
    }

    /**
     * 交互结束：撤掉进行中通知，换成一条持久的完成通知（点开消失、否则留着直到清理）。
     */
    fun completeActionNotification(
        context: Context, notificationId: Int, title: String, result: String
    ) {
        try {
            NotificationManagerCompat.from(context).cancel(notificationId)
        } catch (_: Exception) { }
        try {
            ensureChannel(context)
            val appIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            var pi: PendingIntent? = null
            if (appIntent != null) {
                appIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                pi = PendingIntent.getActivity(
                    context, notificationId, appIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(result.take(200))
                .setStyle(NotificationCompat.BigTextStyle().bigText(result.take(400)))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setOngoing(false)
                .setAutoCancel(true)
            if (pi != null) builder.setContentIntent(pi)
            try {
                NotificationManagerCompat.from(context).notify(notificationId, builder.build())
            } catch (_: SecurityException) { }
        } catch (e: Exception) {
            AgentLogger.log("SYS", "发送交互完成通知失败：${e.message}")
        }
    }

    fun showDownloadProgress(
        context: Context,
        fileName: String,
        downloaded: Long,
        total: Long,
        speedBps: Long = 0L,
        slotId: Int = DOWNLOAD_ID_BASE,
        cancelIntent: PendingIntent? = null
    ) {
        try {
            ensureChannel(context)
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("正在下载 $fileName")
                .setContentText(
                    buildString {
                        append(formatBytes(downloaded))
                        if (total > 0) append(" / ${formatBytes(total)}")
                        if (speedBps > 0) {
                            append(" · ")
                            append(net.xinkong.furagent.shared.util.DownloadSpeedTracker.formatSpeed(speedBps))
                        }
                    }
                )
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(false)

            if (total > 0) {
                val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                builder.setProgress(100, pct, false)
                builder.setSubText("$pct%")
            } else {
                builder.setProgress(0, 0, true)
            }

            if (cancelIntent != null) {
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"),
                    cancelIntent
                )
            }

            try {
                NotificationManagerCompat.from(context)
                    .notify(slotId, builder.build())
            } catch (_: SecurityException) { }
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "发送下载进度通知失败：${e.describe}"
            )
        }
    }

    /**
     * 撤掉某个下载任务的进度通知。
     *
     * @param slotId 该任务的通知 ID；不传则撤掉起始 ID 那条（兼容旧调用）
     */
    fun cancelDownloadProgress(context: Context, slotId: Int = DOWNLOAD_ID_BASE) {
        try {
            NotificationManagerCompat.from(context).cancel(slotId)
        } catch (_: Exception) { }
    }

    private fun ensureSpeechChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(SPEECH_CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    SPEECH_CHANNEL_ID, "语音朗读", NotificationManager.IMPORTANCE_LOW
                ).apply { description = "云端语音朗读进度" }
                mgr.createNotificationChannel(ch)
            }
        } catch (e: Exception) {
            AgentLogger.log("SYS", "创建朗读通知渠道失败：${e.message}")
        }
    }

    /**
     * 朗读进度通知（像下载进度那样常驻，可点「停止」）。
     * @param progress 0f..1f；@param stopIntent 停止按钮的 PendingIntent
     */
    fun showSpeechProgress(
        context: Context,
        progress: Float,
        stopIntent: PendingIntent? = null,
        text: String = ""
    ) {
        try {
            ensureSpeechChannel(context)
            val pct = (progress * 100).toInt().coerceIn(0, 100)
            val preview = text.trim().replace(Regex("\\s+"), " ").take(80)
            val builder = NotificationCompat.Builder(context, SPEECH_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("正在朗读 · $pct%")
                .setContentText(preview.ifBlank { "云端语音" })
                .setSubText("$pct%")
                .setProgress(100, pct, false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setAutoCancel(false)
            if (stopIntent != null) {
                builder.addAction(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    net.xinkong.furagent.shared.i18n.Localization.t("common.cancel"),
                    stopIntent
                )
            }
            try {
                NotificationManagerCompat.from(context).notify(SPEECH_NOTIFICATION_ID, builder.build())
            } catch (_: SecurityException) { }
        } catch (e: Exception) {
            AgentLogger.log("SYS", "发送朗读进度通知失败：${e.message}")
        }
    }

    fun cancelSpeechProgress(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(SPEECH_NOTIFICATION_ID)
        } catch (_: Exception) { }
    }

    /**
     * 更新包下载完成通知：点击直接进系统安装器。
     *
     * 走 FileProvider 生成 content:// URI，Android 7.0+ 必须这样，
     * 否则会抛 FileUriExposedException。
     */
    fun showApkInstall(context: Context, apk: java.io.File) {
        try {
            ensureChannel(context)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apk
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val pi = PendingIntent.getActivity(
                context,
                APK_INSTALL_ID,
                installIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("更新包已下载")
                .setContentText("${apk.name}（${formatBytes(apk.length())}），点此安装")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
            try {
                NotificationManagerCompat.from(context)
                    .notify(APK_INSTALL_ID, builder.build())
            } catch (_: SecurityException) { }
        } catch (e: Exception) {
            AgentLogger.log(
                "SYS",
                "发送安装通知失败：${e.describe}"
            )
        }
    }

    /** 字节数转可读字符串 */
    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> "%.1fKB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1fMB".format(bytes / 1024.0 / 1024.0)
        else -> "%.2fGB".format(bytes / 1024.0 / 1024.0 / 1024.0)
    }

    fun clearLiveActivity(context: Context) {
        try {
            NotificationManagerCompat.from(context).cancel(LIVE_NOTIFICATION_ID)
        } catch (_: Exception) {
            // 取消失败无所谓，静默
        }
    }
}