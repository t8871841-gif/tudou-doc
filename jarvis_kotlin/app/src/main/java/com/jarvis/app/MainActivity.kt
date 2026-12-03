package com.jarvis.app

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.Base64
import android.util.Log
import android.net.TrafficStats
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import com.jarvis.app.asr.OfflineAsr
import com.jarvis.app.asr.OfflineAsrSession
import com.jarvis.app.asr.VoiceNoteRecorder
import com.jarvis.app.brain.ApprovalRequest
import com.jarvis.app.brain.SpeechMood
import com.jarvis.app.brain.ToolApproval
import com.jarvis.app.command.MemoCommands
import com.jarvis.app.command.VoiceNoteProcessor
import com.jarvis.app.hud.GradientLayerView
import com.jarvis.app.hud.HudPalette
import com.jarvis.app.local.LocalLlm
import com.jarvis.app.memory.MemoryService
import com.jarvis.app.net.CustomClient
import com.jarvis.app.skill.SkillService
import com.jarvis.app.skill.SkillTrace
import com.jarvis.app.task.ShizukuHelper
// 真液态玻璃第 1 批：QWEA0 Liquid-Glass-Android v2.0.11（MIT；包名是
// com.example.liquidglass，见库源码 LiquidGlassView.kt:35 / GlassMaterial.kt:14）。
import com.example.liquidglass.GlassMaterial
import com.example.liquidglass.LiquidGlassView
import com.jarvis.app.wake.WakeWordEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 批一：主页复刻 Flutter 版 `home_screen.dart` 的 HUD 布局——深夜蓝对角渐变背景 + 点阵/极光层
 * + 中央呼吸光球舞台 + 对话气泡流 + 底部麦克风/输入区。自检与设置挪到二级页（点屏幕右下角
 * 齿轮图标切换），内容和二期/三期交付时一样，没有改动。
 *
 * 没有照搬的部分（见 V3_CHANGES.md「批一」一节的完整偏差说明）：开机页呼吸 Logo 动画、
 * 舞台里嵌的地球贴图、状态读数条（POWER/LATENCY/SIGNAL 等装饰性数字）、打字机逐字输出。
 */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_ACTION = "jarvis_action"
        const val EXTRA_TEXT = "jarvis_text"
        // jk-v66 前台拉起：任务循环要开应用时，把包名交给 MainActivity，由它在 onResume（已在前台）时代开，Flyme 给全屏。
        const val EXTRA_LAUNCH_PKG = "launch_pkg"
        // 第 3 批·拉起队列过期时间：入队超过 10 秒未执行就丢弃，防幽灵拉起。
        const val LAUNCH_QUEUE_TTL_MS = 10_000L
        const val REQ_PICK_MODEL = 5151
        const val REQ_PROJECTION = 5152
        // 彻底融合第 1 步：竖屏舞台背景图，图库选图（ACTION_OPEN_DOCUMENT 回调）。
        const val REQ_PICK_PORTRAIT_BG = 5153
        // D 批·对话区背景图（与舞台图分开），图库选图（ACTION_OPEN_DOCUMENT 回调）。
        const val REQ_PICK_DIALOGUE_BG = 5154
        // 附件（2026-11-14）：对话框加文件，系统文件选择器回调。
        const val REQ_PICK_ATTACH_FILE = 5155
        // 第 90 批：动态水滴自定义背景，图库选图（ACTION_OPEN_DOCUMENT 回调）。
        const val REQ_PICK_ORILO_BG = 5156
        // 第 99 批：设置页自定义背景，图库选图（ACTION_OPEN_DOCUMENT 回调）。
        // 跟水滴背景的 5156 分开，逻辑上彻底分开、不要重复设置。
        const val REQ_PICK_SETTINGS_BG = 5157
        // 竖屏面板重做：手势只认对话框区（下 1/3）；上 2/3（HUD 动画）不再参与手势。
        const val SWIPE_ZONE_NONE = 0
        const val SWIPE_ZONE_DIALOG = 1
        // S28：对话/面板状态进 onSaveInstanceState 的键（对话记录本身在 ChatHistory 单例里落盘，不走 Bundle）。
        const val KEY_PANEL_OPEN = "panel_open"
        const val KEY_SHOW_INPUT = "show_input"
        // H13：键盘重试间隔（Andee TextInputActivity 同款 IME_RETRY_MS）。
        const val IME_RETRY_MS = 250L
    }

    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    // 显示方式一批：工具调用轨迹行（对话下方的小字状态行）+ 当前没决议的确认卡。
    private lateinit var traceView: TextView
    private var pendingApproval: ApprovalRequest? = null
    private var orbSwitch: android.widget.Switch? = null
    private var orbSwitchUpdating = false
    // jk-v66 前台拉起：待代开的包名队列（M49：单个字段连续拉起会丢第一个）+ 是否已 resumed
    // （onResume 里才代开，保证是前台身份）。L28：设置页开着时暂缓的 assist/晨报/提醒 intent。
    // 第 3 批：队列项改成（包名，入队时间戳），10 秒过期丢弃，防幽灵拉起。
    private val pendingLaunchQueue = ArrayDeque<Pair<String, Long>>()
    private var deferredAssistIntent: Intent? = null
    private var isResumed = false
    private lateinit var homePanel: LinearLayout
    private lateinit var contentView: LinearLayout
    // Orilo 主界面第 6 批：Orilo 面板（homePanel 里的另一套主界面，与舞台/对话二选一显示）
    // 上半水滴主视觉 + 下半对话区（滚动、每条消息一个玻璃气泡）；底部麦克风行两套风格共用，不另建。
    private lateinit var oriloPanel: LinearLayout
    private lateinit var oriloChatList: LinearLayout
    private lateinit var oriloChatScroll: ScrollView
    // Orilo 对话区打字机：新助手回复一句一句打进最新一条气泡的正文（2026-11-15 用户要求，照视频）。
    private var oriloTypeRunnable: Runnable? = null
    private var oriloTypingBody: TextView? = null
    private var oriloTypingFullText: String = ""
    // renderHistoryBubbles 重建经典气泡时为 true：addBubble 的 Orilo 同步跳过它，
    // 对话区由 refreshOriloChat 全量重建（问候语那句 record=true，不能只靠 record 区分）。
    private var rebuildingBubbles = false
    private var oriloDroplet: com.jarvis.app.orilog.DropletGlView? = null
    // 第 80 批：OriloBackgroundView（AGSL）不再上屏。背景和水滴合成一套 GL 渲染——
    // DropletGlView 全屏，自己贴 FBO 背景纹理、水滴采同一份纹理，颜色同步是结构保证的。
    // OriloBackgroundView.kt 文件留着：phaseAt()/hueColor()/TUNE_* 是静态工具，
    // DropletGlRenderer 还在用它们算光斑位置和颜色。
    // 竖屏第 1 批：根布局（横屏时 WebView 回这里全屏）与舞台（竖屏时 WebView 进这里，上 2/3）。
    private lateinit var rootLayout: FrameLayout
    private lateinit var stageLayout: FrameLayout
    private lateinit var settingsScroll: ScrollView
    private lateinit var chatList: LinearLayout
    private lateinit var chatScroll: ScrollView
    // 原生竖屏面板（下 1/3）：panelScroll 与 chatScroll 同占权重 1 的位置，二选一显示。
    private lateinit var panelList: LinearLayout
    private lateinit var panelScroll: ScrollView
    private lateinit var chatInput: EditText
    private lateinit var inputRow: LinearLayout
    // M34：发送按钮引用，发送中与输入框一起置灰/禁用。
    private var sendButton: Button? = null
    private var stageImageView: ImageView? = null
    private lateinit var muteButton: ImageButton
    private lateinit var keyboardToggle: ImageButton
    // 竖屏第 4 批：设置齿轮从顶栏移到屏幕右下角（底部麦克风行最右端），只在竖屏对话框态显示。
    private lateinit var settingsGearButton: ImageButton
    // 真液态玻璃第 2 批：设置齿轮的玻璃壳——齿轮的显示/隐藏（refreshSettingsGear）
    // 要改壳的可见性，光藏图标会留一个空玻璃圆。
    private lateinit var settingsGearWrap: LiquidGlassView
    // 麦克风动效（默认对话框）：待机无动效；聆听脉冲环、思考旋转弧、回复均衡条。
    // 状态源是 JarvisAgent.onStateChanged（idle/listening/thinking/speaking），见 onAgentStateChanged。
    private lateinit var micButton: View
    private lateinit var micFxWrap: FrameLayout
    private lateinit var micPulseRing1: View
    private lateinit var micPulseRing2: View
    private lateinit var micArcView: View
    private lateinit var micEqRow: LinearLayout
    private var micEqBars: List<View> = emptyList()
    private var micPulseAnimator: ValueAnimator? = null
    private var micArcAnimator: ObjectAnimator? = null
    private val micEqAnimators = mutableListOf<ObjectAnimator>()
    private lateinit var memoryListContainer: LinearLayout
    private lateinit var skillListContainer: LinearLayout
    private lateinit var localStatusView: TextView

    // 设置二级页面：目录 + 分页宿主（真机反馈：不再十个分区一长条）
    private lateinit var settingsListPanel: LinearLayout
    private lateinit var settingsPageHost: LinearLayout
    private lateinit var settingsPageContent: LinearLayout
    private val settingsPages = mutableMapOf<String, LinearLayout>()
    // 第 111 批：工具审批页的行状态——页是启动时建一次的，档位文字存在这里，
    // refreshToolApprovalRows() 在打开页时（与每次点按后）重算。
    private val toolApprovalModeViews = mutableMapOf<String, TextView>()
    private lateinit var toolApprovalSummaryView: TextView
    // 第 112 批：语音纪要页的状态——页是启动时建一次的，录音状态与最近备忘
    // 存在这里，refreshVoiceNoteRows() 在打开页时（与每次处理完后）重算；
    // 计时刷新是 Handler 每 500ms 推一次，只在录音中跑。
    private lateinit var voiceNoteStatusView: TextView
    private lateinit var voiceNoteResultView: TextView
    private lateinit var voiceNoteMemoList: LinearLayout
    private var voiceNoteRecordButton: Button? = null
    // 第 119 批：定时任务页的任务列表容器——页是启动时建一次的，行在
    // refreshScheduledTaskRows() 里打开页时（与每次点按后）重建。
    private lateinit var scheduledTaskRowsContainer: LinearLayout
    private val voiceNoteTimerRunnable = object : Runnable {
        override fun run() {
            if (!::voiceNoteStatusView.isInitialized) return
            if (!VoiceNoteRecorder.isRecording()) return
            voiceNoteStatusView.text = "录音中 ${fmtVoiceNoteElapsed(VoiceNoteRecorder.elapsedMs())} · 电平 ${(VoiceNoteRecorder.level() * 100).toInt()}%"
            main.postDelayed(this, 500)
        }
    }

    // 竖屏舞台动态/静态（设置「主界面」）：模式状态行 + 静图状态行，字段化以便
    // onActivityResult 与 openSettingsPage 都能刷新（设置页只建一次，状态行不跟着重建）。
    private lateinit var stageModeStatusText: TextView
    private lateinit var portraitBgStatusText: TextView
    // D 批·对话区背景图：全屏照片层（root 最底层）+ 状态行，字段化以便
    // onActivityResult 与设置按钮都能刷新。
    private var dialogueBgImageView: ImageView? = null
    private lateinit var dialogueBgStatusText: TextView
    private lateinit var oriloBgStatusText: TextView
    private lateinit var oriloBgCustomRows: LinearLayout
    // 第 99 批·设置页背景：自己的状态行 + 自定义行 + 全屏照片层，跟水滴背景的
    // 字段分开，逻辑上彻底分开。
    private var settingsBgImageView: ImageView? = null
    private lateinit var settingsBgStatusText: TextView
    private lateinit var settingsBgCustomRows: LinearLayout
    // Shizuku 配对：状态行 + 配对按钮，字段化以便进页与点按钮后都能刷新。
    private lateinit var shizukuStatusText: TextView
    private lateinit var shizukuPairButton: Button
    // 长期记忆条数（原生面板 Agent 调度 LEARNING 行的真实信号），null=还没取到。
    private var lastMemoryCount: Int? = null
    private var memoryCountLoading = false

    // 批三：记忆列表加载/删除等异步 UI 操作的作用域，onDestroy 取消
    private val uiScope = MainScope()
    private var showingSettings = false
    // 竖屏面板重做：左滑进原生面板、右滑回对话框的手势跟踪（只看不拦，见 dispatchTouchEvent）。
    // 只认对话框区（下 1/3）里的手势——上 2/3（HUD 动画）不再参与手势；
    // 面板开合状态由原生布尔值跟踪（setNativePanel 是唯一改它的地方，所以不会跑偏）。
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipePointerId = -1
    private var swipeTracking = false
    private var swipeZone = SWIPE_ZONE_NONE
    private var hudPanelOpen = false
    private var showInput = false
    private var chatInFlight = false
    // S24 看门狗的代际号：每条受理的发送加一，看门狗只重置自己那一代，避免误清后一条。
    private var chatFlightSeq = 0

    private val main = Handler(Looper.getMainLooper())

    // M45：横屏前台低频刷新（8 秒，只推系统状态与 Agent 调度），onPause 时停掉。
    private var hudPeriodicRunning = false
    private val hudPeriodicRunnable = Runnable { runHudPeriodicRefresh() }
    // L27：语音开关翻转的互斥锁（HudBridge 在桥接线程翻、底部按钮在主线程翻，快速连点会打架）。
    private val voiceToggleLock = Any()

    // 彻底融合第 1 步：HUD WebView 从 HudActivity 搬进来，常驻只建一次；
    // 竖屏第 1 批：竖屏进舞台（上 2/3）继续渲染，横屏回根布局全屏显示。
    // 第 2 步（桥接）：页面说话/打字改走原生 HudBridge；状态改 onStateChanged 回调推送，
    // 500ms 轮询已删。面板假数据不动，等第 3 步接真数据。
    private lateinit var hudWebView: WebView
    private lateinit var hudAssetLoader: WebViewAssetLoader
    private var hudPageLoaded = false
    private var hudLastPushedState: String? = null

    // 彻底融合第 3 步：面板真数据。
    // C14/L12：对话记录在 ChatHistory 单例里（80 条 / 4000 字，每次 add 后落盘到
    // filesDir/chat_history.json），不另存内存列表；MainActivity 只读它渲染气泡。
    // 上下行速率采样基线（TrafficStats 累计值 + 采样时刻；两次推送之间算平均速率，
    // 基线在 setupHudWebView 里先取一次，第一次推送就有约 1~2 秒的短窗口速率）。
    private var hudLastRxBytes = -1L
    private var hudLastTxBytes = -1L
    private var hudLastNetMs = 0L

    // 原生竖屏面板的数据缓存：今日提醒行（渲染面板时现算现存）与天气（取数后缓存）。
    private var lastScheduleRows: List<Triple<Long, String, String>> = emptyList()
    private var lastWeatherInfo: com.jarvis.app.data.WeatherTool.WeatherInfo? = null
    // M46：天气缓存带时间戳（30 分钟过期）与取数时的城市；L25：在途请求去重。
    private var lastWeatherAtMs = 0L
    private var lastWeatherCity = ""
    private var weatherFetching = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // C14：对话记录单例先初始化（init 即 load，读 filesDir/chat_history.json），
        // 再建界面——buildChatPanel 与 renderHistoryBubbles 都从它读记录。
        ChatHistory.init(this)

        // 第 92 批：全面屏 edge-to-edge——状态栏改透明，背景延到屏幕顶，图标浮在上面。
        // 批八的沉浸式隐藏状态栏，截图时藏起来的那块渲成纯黑带（v117/v121/v125 三张
        // 截图量出来一模一样，约 82px）；改成透明栏，黑带就没了。
        // 图标颜色跟主界面风格走：动态水滴档背景浅、用深色图标；经典档背景深、用浅色图标。
        // 底部不用管：手机默认全屏、手势条本来就没有（2026-11-27 用户确认）。
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = JarvisPrefs.isOriloStyle(this)

        val root = FrameLayout(this)
        rootLayout = root
        // 全息效果已删（2026-10-27）：背景回到渐变层 + 光晕点阵（原 fallback）。
        root.addView(
            GradientLayerView(
                this,
                intArrayOf(HudPalette.BG_TOP, HudPalette.BG_MID, HudPalette.BG_BOTTOM),
                floatArrayOf(0f, 0.5f, 1f), diagonal = true
            ),
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
        // 彻底融合第 1 步：竖屏不要任何动效——动态光晕点阵背景（HudBackgroundView）
        // 不再加进来；背景只留上面那层 GradientLayerView 纯色渐变。
        // 批八：原先这里还盖着一层全屏黑色半透明渐变膜（上 65% 黑→中透明→下 80% 黑），
        // 整个界面发朦就是它——按用户要求撤掉；背景的光晕+点阵（上一层）与底部玻璃框保留不动。

        // 竖屏第 4 批：顶栏已撤（齿轮移到屏幕右下角），内容列只剩 homePanel（舞台 + 对话 + 输入行）。
        contentView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        homePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            // 方案 A·底色：整屏一块深空底——渐变只做在 homePanel 上一次（上 2/3 被
            // 不透明的 HUD WebView 盖住，看不见；对话区露出渐变的下半段）。
            background = deepSpaceBackground()
        }
        stageLayout = buildStage()
        homePanel.addView(stageLayout)
        buildChatPanel()
        homePanel.addView(chatScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        // 原生竖屏面板重做：panelScroll 与 chatScroll 同占下 1/3（权重 1），初始藏起；
        // 开面板时两者互换显示，stageLayout（上 2/3）不动，buildBottomPanel() 始终可见。
        buildNativePanel()
        homePanel.addView(panelScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        // Orilo 主界面第 1 批：Orilo 面板与对话区同占下 1/3 权重位置（权重 1），初始藏起；
        // 切 Orilo 时舞台/对话/原生面板三者藏起、只留它 + 共用的底部麦克风行。放 bottomPanel
        // 前面：竖排里后加的在下，Orilo 面板必须在麦克风行上面。
        homePanel.addView(buildOriloPanel(), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        homePanel.addView(buildBottomPanel())
        contentView.addView(homePanel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        settingsScroll = buildSettingsPanel().apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            // 方案 A·底色：设置是全屏覆盖页，自己的渐变从顶到底（与对话区同款），
            // 原来无独立背景、透出根布局的深紫渐变，玻璃行跟对话区读起来不一致。
            background = deepSpaceBackground()
        }
        // 设置页是根布局上的覆盖层（不再塞进竖屏内容列里），横竖屏都能打开。
        root.addView(settingsScroll)

        root.addView(contentView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)

        // D 批·对话区背景图：全屏照片层，垫在 contentView 与 settingsScroll 下面，
        // 但必须在 GradientLayerView（不透明紫渐变，root index 0）之上——插 index 0
        // 会被它全盖住，照片永远看不见。没选图时 GONE，homePanel 与 settingsScroll
        // 沿用深空渐变。CENTER_CROP：照片铺满屏，裁边不留黑条。
        dialogueBgImageView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }.also { root.addView(it, 1) }
        refreshDialogueBackground()

        // 第 80 批（用户令，方案一）：整页流动底改由 DropletGlView 全屏画——
        // 根布局上的全屏层，插 index 2：对话背景照片层（index 1）之上、设置页与内容列之下；
        // Orilo 档才显示，经典档藏起，盖住照片层（Orilo 整页就是流动底，不露对话照片）。
        // GL 自己贴 FBO 背景纹理，水滴采同一份纹理，颜色同步是结构保证的。
        // OriloBackgroundView（AGSL）不再上屏。
        oriloDroplet = com.jarvis.app.orilog.DropletGlView(this).apply {
            visibility = View.GONE
        }
        root.addView(oriloDroplet, 2, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // 第 99 批·设置页背景：自己的全屏照片层，插 index 3——GL 层（index 2）之上、
        // 设置页（settingsScroll）之下。只在设置页自定义在用时显示，主界面看不见它，
        // 跟水滴背景的 GL 层互不干扰。CENTER_CROP：照片铺满屏，裁边不留黑条。
        settingsBgImageView = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }.also { root.addView(it, 3) }

        // HUD WebView 常驻（只建一次），竖屏藏起来停渲染，横屏全屏显示；再按当前方向摆一次。
        setupHudWebView(root)
        applyOrientationLayout()
        // Orilo 主界面第 1 批：按设置里的风格摆主界面（经典 / Orilo 二选一）。
        applyMainStyle()

        // 第 2 步：状态变化同时推给 HUD（setState）；问答文字走 addBubble 时一并推给 HUD 字幕
        // （addBubble 是打字与语音两条路的唯一汇合点——语音回复走 onReplyText、打字回复走
        // sendChat/askChatCustom，都落进 addBubble；只在回调里推会漏掉打字回复）。
        JarvisAgent.onStateChanged = { s -> main.post { onAgentStateChanged(s); pushHudState(s) } }
        // 真机反馈（jk-v11）：语音问答同步进对话——用户的话和回复都落成气泡
        JarvisAgent.onUserText = { t -> runOnUiThread { clearTraceLine(); addBubble(t, mine = true) } }
        JarvisAgent.onReplyText = { t -> runOnUiThread { clearTraceLine(); addBubble(t, mine = false) } }
        // 差距 17：收音中途文字只推 HUD 字幕 PARTIAL（打字行 transient），不定稿、
        // 不进 addBubble、不记 ChatHistory；定稿（FINAL）仍走 onUserText → addBubble。
        JarvisAgent.onPartialText = { t -> runOnUiThread { pushHudSubtitle("you", t, SubtitleKind.PARTIAL) } }
        // 语音指令动 HUD 的桥：本地指令层（拆解等）把 JS 串交过来，在主线程喂给 HUD WebView。
        JarvisAgent.onRunHudJs = { js -> runOnUiThread { hudWebView.evaluateJavascript(js, null) } }
        // 显示方式一批：大脑调工具时的轨迹行 + 审批确认卡。轨迹行只显示最新一行，
        // 最终回复一到就清掉（见上面 onUserText/onReplyText 里的 clearTraceLine）；
        // 确认卡只在 Activity 在前台时接——切后台时返回 false，大脑不等卡、
        // 直接让模型在对话里问（第 111 批的提示词行为）。
        JarvisAgent.onProgressText = { t -> runOnUiThread { showTraceLine(t) } }
        JarvisAgent.onApprovalRequest = { req ->
            if (!isResumed) false
            else { runOnUiThread { showApprovalCard(req) }; true }
        }
        onAgentStateChanged(JarvisAgent.currentState())

        // S28：进程被杀/旋转后按保存的状态重建面板（对话记录在 ChatHistory 单例里落盘，
        // 不走 Bundle，直接从单例渲染）。
        renderHistoryBubbles()
        if (savedInstanceState?.getBoolean(KEY_PANEL_OPEN, false) == true) setNativePanel(true)
        if (savedInstanceState?.getBoolean(KEY_SHOW_INPUT, false) == true) showInputRow()
        handleAssistIntent(intent)
        // 批二：常驻与否现在是"设置里记住的选择"，不再是每次开 App 都无条件偷偷启动。
        if (JarvisPrefs.isKeepAliveEnabled(this)) startKeepAlive(manual = false)
        // 第 117 批：App 启动时把系统信息缓存热一轮（短信/通话/日程，近 7 天），
        // 后台线程跑、失败不吭声；通知是监听器随到随存的，不走这里。
        Thread {
            runCatching { com.jarvis.app.command.SysinfoCollector.harvestIfStale(this) }
        }.start()
    }

    /** S28：只保存面板/输入行开关。对话记录在 ChatHistory 单例里落盘，不走 Bundle、不另开存储。 */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PANEL_OPEN, hudPanelOpen)
        outState.putBoolean(KEY_SHOW_INPUT, showInput)
    }

    /** C14：按 ChatHistory 单例重建气泡（旋转/回前台都从单例读，不另存内存列表）。
     * 记录为空时才放一句问候语（addBubble 会把它记进单例，下次启动从落盘读回，不重复）。 */
    private fun renderHistoryBubbles() {
        if (!::chatList.isInitialized) return
        chatList.removeAllViews()
        val snap = ChatHistory.snapshot()
        // 重建期间 addBubble 的 Orilo 同步跳过（对话区由 refreshOriloChat 全量重建）；
        // 问候语那句 record=true，不能只靠 record 区分。
        rebuildingBubbles = true
        try {
            if (snap.isEmpty()) {
                addBubble("你好，先生。我是 Jarvis，打字发消息或点麦克风说话都行。", mine = false)
                return
            }
            snap.forEach { e -> addBubble(e.text, mine = e.role == ChatHistory.Role.USER, record = false, ts = e.ts) }
        } finally {
            rebuildingBubbles = false
        }
    }

    // ---------- 中央区域：竖屏静图舞台（彻底融合第 1 步） ----------
    // 银河动画已封存：舞台不再建 GalaxyHoloStageView，改成一张静图（居中裁剪），
    // 默认图是 HUD 默认皮肤静帧，设置「主界面」里可从图库自选；唤醒词胶囊已撤（开关在设置里），
    // 舞台上 2/3 只留核心动画与四个演示快捷键。
    // 竖屏第 1 批：舞台改占上部 2/3（权重 2:1），里面放 HUD WebView（动画），静图藏起来；对话在下 1/3 ----------

    private fun buildStage(): FrameLayout {
        val stage = FrameLayout(this)
        // 竖屏比例微调（2026-11-05）：舞台权重 2f→2.4f，多出来的空间给全息；
        // 对话区权重仍是 1f，能滚，不用多给。舞台变高后纵横比变小，
        // 全息 WebGL 的横向视野会收窄一点，但幅度小（约 7%），核心留有余量，不会裁到。
        stage.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 2.4f)
        stageImageView = ImageView(this).apply {
            // 静态图改 FIT_CENTER：舞台变高后整图仍完整显示，不裁剪（原 CENTER_CROP 会裁边）。
            scaleType = ImageView.ScaleType.FIT_CENTER
        }.also {
            stage.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        refreshStageImage()
        return stage
    }

    // ---------- Orilo 主界面第 6 批：水滴主视觉面板 ----------
    // 结构：上半一颗动态水滴（居中）+ 下半对话区（滚动、每条消息一个玻璃气泡、字号 15 不动）；
    // 标题已删（2026-11-15 用户要求）。输入/麦克风/设置走下面共用的 buildBottomPanel，不另建。
    // 整页流动底是根布局上的 DropletGlView 全屏层（第 80 批，applyMainStyle 里开关），本面板背景透明。
    // Orilo 档下舞台/对话/原生面板三者藏起，只留它。
    private fun buildOriloPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            // 第 85 批（用户令：对话框离手机边太远）：面板左右边距 24→8dp。
            setPadding(dp(8), dp(16), dp(8), dp(8))
        }
        // 上半：水滴占一半空间，居中 220dp。
        val dropWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        // 第 80 批：DropletGlView 不再放进 dropWrap——它已是根布局上的全屏层
        // （上面建的，index 2），自己全屏画背景 + 水滴。dropWrap 只留作占位，
        // 撑起上半屏空间，让对话区待在下半屏。水滴屏上位置不变（Renderer 里
        // cy 按整屏 22.5% 算，即原来上半屏 45% 的位置）。
        // 第 23 批：外面左下聚光 = 水滴左下再往外 0.5r——水滴落位后算一次，传给背景 View。
        // 第 37 批：删掉——GL View 不透明，把背景 View 的聚光/影子全盖住了（Claude 第 36 批
        // 审查指出）；外面聚光和影子已挪进 GL 水滴着色器里画。
        panel.addView(dropWrap)
        // 下半：对话区——可滚动的对话记录，每条消息单独一个玻璃气泡（跟经典气泡同一套），
        // 不再是整块玻璃板（2026-11-16 用户要求跟经典一样）。
        oriloChatList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // 第 85 批：左右内边距 12→0dp（只留上下 12dp 呼吸），字贴边。
            setPadding(0, dp(12), 0, dp(12))
        }
        oriloChatScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(oriloChatList, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        panel.addView(oriloChatScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        refreshOriloChat()
        oriloPanel = panel
        return panel
    }

    /** 主界面风格切换的唯一入口：经典 ↔ Orilo；切 Orilo 时原生面板关掉（第 1 批 Orilo 里
     * 没有左滑面板，天气/日程走语音），HUD WebView 的暂停走 applyOrientationLayout 的 Orilo 分支。 */
    private fun applyMainStyle() {
        if (!::oriloPanel.isInitialized) return
        val orilo = JarvisPrefs.isOriloStyle(this)
        stageLayout.visibility = if (orilo) View.GONE else View.VISIBLE
        chatScroll.visibility = if (orilo || hudPanelOpen) View.GONE else View.VISIBLE
        panelScroll.visibility = if (!orilo && hudPanelOpen) View.VISIBLE else View.GONE
        oriloPanel.visibility = if (orilo) View.VISIBLE else View.GONE
        // 第 80 批：整页流动底现在是根布局上的 DropletGlView 全屏层（GL 自己画背景
        // + 水滴）；Orilo 档下显示它，并把 homePanel 背景置空、让流动底透满整页
        // （含底部麦克风行）。经典档藏起它，homePanel 背景不动（对话背景图那路
        // 在 refreshDialogueBackground 里管）。
        oriloDroplet?.visibility = if (orilo) View.VISIBLE else View.GONE
        if (orilo) homePanel.background = null
        if (!orilo) cancelOriloTyping() // 经典档下对话区藏着，打字机不用跑。
        if (orilo) {
            if (hudPanelOpen) hudPanelOpen = false
            refreshOriloChat()
            // 第 23 批：切到 Orilo 档时也重算一次外面聚光位置（面板刚显示、落位可能变了）。
            // 第 37 批：删掉——外面聚光/影子已在 GL 水滴着色器里，背景 View 那份被 GL 盖住。
        }
        refreshSettingsGear()
        // 第 99 批：风格切换时重算设置页背景——设置页背景只读自己的 key，
        // 跟水滴背景彻底分开；切风格不影响设置页背景。
        refreshDialogueBackground()
    }

    /** Orilo 对话区：按 ChatHistory 重建全部气泡（用户右、助手左，字号 15 不动）；
     * 没有记录时放一句问候语。 */
    private fun refreshOriloChat() {
        if (!::oriloChatList.isInitialized) return
        cancelOriloTyping()
        oriloTypingBody = null
        oriloTypingFullText = ""
        oriloChatList.removeAllViews()
        val entries = ChatHistory.snapshot()
        if (entries.isEmpty()) {
            oriloChatList.addView(oriloChatBubble("你好，先生。我是 Jarvis，打字发消息或点麦克风说话都行。", false).first)
        } else {
            for (e in entries) {
                oriloChatList.addView(oriloChatBubble(e.text, e.role == ChatHistory.Role.USER).first)
            }
        }
        scrollOriloChatToBottom()
    }

    /** 对话区里的一条消息：没有“谁·几点”那行头；正文黑体黑字 16sp，不截断，整段显示。
     *  第 82 批（用户令）：对话框去掉液态玻璃，不要气泡底，直接就是背景——
     *  正文直接印在背景上。字一直是黑色（无论背景怎么变），字号 15→16sp。
     *  返回（气泡，正文）——打字机要往正文里逐字打。 */
    private fun oriloChatBubble(text: String, mine: Boolean): Pair<View, TextView> {
        val body = TextView(this).apply {
            this.text = text
            textSize = 16f
            setTextColor(Color.BLACK)
            typeface = Typeface.DEFAULT_BOLD
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(4), 0, 0)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // 第 85 批：内容左右内边距 16→8dp；字左缘 = 面板 8 + 列表 0 + 内容 8 = 16dp。
            setPadding(dp(8), dp(12), dp(8), dp(12))
            addView(body)
        }
        // 气泡在 oriloChatList 里的位置与尺寸：第 85 批起与经典气泡分开——
        // 对侧边距 48→16dp，消息宽度放满（用户令：对话框离手机边太远）。
        val bubbleLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            topMargin = dp(6); bottomMargin = dp(6)
            marginStart = if (mine) dp(16) else 0
            marginEnd = if (mine) 0 else dp(16)
        }
        // 第 82 批（用户令：对话框去掉液态玻璃，不要气泡底，直接就是背景）：
        // 两支的 LiquidGlassView 包裹整段删掉，content 就是气泡本身——没有玻璃、
        // 没有底色，正文直接印在背景上。位置与边距（bubbleLp）不动；content 自带
        // 的 16/12dp 内边距保留，给字留呼吸空间。经典档的 addBubble 不动。
        content.layoutParams = bubbleLp
        return content to body
    }

    private fun scrollOriloChatToBottom() {
        if (!::oriloChatScroll.isInitialized) return
        oriloChatScroll.post { oriloChatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- Orilo 对话区：打字机效果（2026-11-15 用户要求） ----------
    // 照视频：正文一句一句打出来。新回复来时先把上一条没打完的气泡补成整句，再新起一个气泡打这条。
    // 速度按长度自适应（总长约 1.2~2.2 秒）；超过 120 字直接整句显示（打字机打不完）。
    private fun typeOriloChat(text: String) {
        // 上一条没打完的气泡先补成整句（不然列表里会留半句）。
        oriloTypingBody?.let { if (oriloTypingFullText.isNotEmpty()) it.text = oriloTypingFullText }
        oriloTypingBody = null
        cancelOriloTyping()
        if (text.isEmpty() || !::oriloChatList.isInitialized) return
        val (bubble, body) = oriloChatBubble("", false)
        oriloChatList.addView(bubble)
        if (oriloChatList.childCount > 100) oriloChatList.removeViewAt(0)
        scrollOriloChatToBottom()
        if (!JarvisPrefs.isOriloStyle(this) || text.length > 120) {
            // 经典档下对话区藏着，打了也看不见，直接放整句。
            body.text = text
            return
        }
        oriloTypingBody = body
        oriloTypingFullText = text
        val interval = (1200L / text.length).coerceIn(18L, 40L)
        var shown = 0
        val runnable = object : Runnable {
            override fun run() {
                shown++
                body.text = text.substring(0, shown.coerceAtMost(text.length))
                scrollOriloChatToBottom()
                if (shown < text.length) {
                    main.postDelayed(this, interval)
                } else {
                    oriloTypeRunnable = null
                    oriloTypingBody = null
                    oriloTypingFullText = ""
                }
            }
        }
        oriloTypeRunnable = runnable
        main.post(runnable)
    }

    private fun cancelOriloTyping() {
        oriloTypeRunnable?.let { main.removeCallbacks(it) }
        oriloTypeRunnable = null
    }

    private fun onAgentStateChanged(state: String) {
        // 主界面已无状态文字（舞台与 SYSTEM ACTIVE 行均按用户要求删除），
        // 状态只靠徽章/悬浮球颜色与动效表达；唤醒词胶囊已撤，开关在设置里。
        updateMicFx(state)
        // Orilo 第 1 批：水滴大小跟待机走——待机（idle）缩、有睡觉的感觉，干活胀回满；
        // 颜色不跟状态（水滴是固定玻璃色）。非 idle 一律算干活。
        oriloDroplet?.setAwake(state != "idle")
        // 原生竖屏面板开着时，大脑那格的 Agent 调度跟着状态刷新。
        if (hudPanelOpen) renderNativePanel()
    }

    /** 麦克风动效：按 JarvisAgent 状态切动画（idle 无动效；listening 脉冲环；thinking 旋转弧；speaking 均衡条）。
     * 先停掉当前所有动效再起新的；回 idle 时只停不停留。onAgentStateChanged 里调用（主线程）。 */
    private fun updateMicFx(state: String) {
        if (!::micFxWrap.isInitialized) return
        // L32：停止态指示——忙时麦克风钮变暗并改文案为“点按停止”，闲时恢复。
        if (::micButton.isInitialized) {
            micButton.contentDescription = if (state == "idle") "开始说话" else "点按停止"
            micButton.alpha = if (state == "idle") 1f else 0.65f
        }
        stopMicFx()
        when (state) {
            "listening" -> {
                micPulseRing1.visibility = View.VISIBLE
                micPulseRing2.visibility = View.VISIBLE
                micPulseAnimator?.start()
            }
            "thinking" -> {
                micArcView.visibility = View.VISIBLE
                micArcAnimator?.start()
            }
            "speaking" -> {
                micEqRow.visibility = View.VISIBLE
                micEqAnimators.forEach { it.start() }
            }
            // "idle" 及其他：无动效，恢复静态。
        }
    }

    /** 停掉麦克风全部动效并恢复静态：取消 Animator、藏起动效层、复位各属性。 */
    private fun stopMicFx() {
        micPulseAnimator?.cancel()
        micArcAnimator?.cancel()
        micEqAnimators.forEach { it.cancel() }
        if (!::micFxWrap.isInitialized) return
        micPulseRing1.visibility = View.GONE
        micPulseRing2.visibility = View.GONE
        micArcView.visibility = View.GONE
        micEqRow.visibility = View.GONE
        micPulseRing1.scaleX = 1f
        micPulseRing1.scaleY = 1f
        micPulseRing1.alpha = 0f
        micPulseRing2.scaleX = 1f
        micPulseRing2.scaleY = 1f
        micPulseRing2.alpha = 0f
        micArcView.rotation = 0f
        micEqBars.forEach { it.scaleY = 1f }
    }

    /** 脉冲环的一帧：从麦克风大小向外扩到 1.45 倍、同时渐隐。 */
    private fun setPulseRing(ring: View, p: Float) {
        val s = 1f + 0.45f * p
        ring.scaleX = s
        ring.scaleY = s
        ring.alpha = 0.9f * (1f - p)
    }

    /** 脉冲环的描边：透明底、2dp 青色圆环。 */
    private fun makeMicRingDrawable(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.TRANSPARENT)
        setStroke(dp(2), 0xFF00F0FF.toInt())
    }

    /** 思考态的旋转弧：270° 圆弧，3dp 青色描边，圆角端点；用 View.onDraw 直接画，不另建 Drawable 类。 */
    private fun makeMicArcView(): View = object : View(this) {
        init {
            setWillNotDraw(false)
        }

        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFF00F0FF.toInt()
            strokeWidth = dp(3).toFloat()
            strokeCap = Paint.Cap.ROUND
        }
        private val arcRect = RectF()
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val inset = arcPaint.strokeWidth / 2f + dp(1).toFloat()
            arcRect.set(inset, inset, width - inset, height - inset)
            canvas.drawArc(arcRect, -90f, 270f, false, arcPaint)
        }
    }

    // ---------- 彻底融合第 1 步：HUD WebView 常驻 + 横竖屏切换 ----------

    /** HUD WebView 从 HudActivity 原样搬进来：WebViewAssetLoader 喂 assets、
     * onPageFinished 注入演示菜单、500ms 状态轮询；只建一次，竖屏在舞台里（上 2/3）、横屏回根布局全屏。 */
    private fun setupHudWebView(parent: FrameLayout) {
        hudAssetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        hudWebView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // 第 2 步：挂原生桥（window.JarvisBridge），必须在 loadUrl 之前挂。
            addJavascriptInterface(HudBridge(), "JarvisBridge")
            // hud 是 Three.js WebGL；竖屏第 1 批起竖屏也在舞台里渲染（不再藏起停渲染）。
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return hudAssetLoader.shouldInterceptRequest(request.url)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    hudPageLoaded = true
                    injectDemoMenu()
                    injectHudBridge()
                    // 页面刚加载完，把当前状态同步一次（横屏启动时 applyOrientationLayout
                    // 里的推送因页面没加载完被拦掉了，这里补上）。
                    hudLastPushedState = null
                    pushHudState(JarvisAgent.currentState())
                    // 第 3 步：面板真数据 + 对话记录进 HUD。
                    pushHudPanels()
                    pushHudHistory()
                }
            }
            // 把页面 console 打到 logcat，tag HudWebView：真机上 HUD 出问题先看这里。
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    Log.d(
                        "HudWebView",
                        "[${message.messageLevel()}] ${message.message()} " +
                            "(${message.sourceId()}:${message.lineNumber()})"
                    )
                    return true
                }
            }
        }
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        parent.addView(hudWebView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        hudWebView.loadUrl("https://appassets.androidplatform.net/assets/hud/index.html")
        // 第 3 步：上下行速率的采样基线先取一次，页面加载完第一次推系统状态时，
        // 距此约 1~2 秒，算出的就是短窗口内的真实平均速率。
        hudLastRxBytes = TrafficStats.getTotalRxBytes()
        hudLastTxBytes = TrafficStats.getTotalTxBytes()
        hudLastNetMs = SystemClock.elapsedRealtime()
        // 设置页永远在最上面（WebView 后加会盖住它，打开设置时 applyOrientationLayout 也会藏起 WebView）。
        settingsScroll.bringToFront()
    }

    /** 按当前方向摆两套内容：竖屏 HUD 在舞台（上 2/3）+ 原生对话（下 1/3）、横屏 HUD 全屏；设置页开着时两套都藏，只留设置层。
     * 第 2 步：500ms 轮询已删；切到横屏时把当前状态与模型配置再推一次（竖屏期间状态变过，
     * hudLastPushedState 已记下最新值，先清掉再推，否则去重会吞掉这次同步）。 */
    private fun applyOrientationLayout() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (showingSettings) {
            contentView.visibility = View.GONE
            hudWebView.visibility = View.GONE
            hudWebView.onPause()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            return
        }
        if (JarvisPrefs.isOriloStyle(this)) {
            // Orilo 第 1 批：横竖屏都显示 Orilo 面板，HUD WebView 始终暂停（省电），不走经典的方向分支。
            contentView.visibility = View.VISIBLE
            hudWebView.visibility = View.GONE
            hudWebView.onPause()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            refreshSettingsGear()
            return
        }
        if (landscape) {
            moveHudWebViewToRoot()
            contentView.visibility = View.GONE
            refreshSettingsGear()
            hudWebView.visibility = View.VISIBLE
            hudWebView.onResume()
            hudLastPushedState = null
            pushHudState(JarvisAgent.currentState())
            hudWebView.evaluateJavascript("try{if(window.__jarvisRefreshModel)__jarvisRefreshModel()}catch(e){}", null)
            // 第 3 步：切横屏时面板真数据再推一次。
            pushHudPanels()
            // 横屏看 HUD 时不熄屏；回竖屏即恢复。
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            // 竖屏：舞台按动态/静态偏好摆（动画=WebView 进舞台，静态=WebView 藏起暂停、静图显示）；对话框在下 1/3。
            applyPortraitStage()
            contentView.visibility = View.VISIBLE
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            refreshSettingsGear()
        }
    }

    /** 竖屏第 4 批：设置齿轮只在竖屏对话框态显示——左滑进 HUD 面板时藏起，横屏也藏起。
     * 设置页打开时 contentView 整个藏起，齿轮自然不可见，这里不用另判 showingSettings。 */
    private fun refreshSettingsGear() {
        if (!::settingsGearWrap.isInitialized) return
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        settingsGearWrap.visibility = if (portrait && !hudPanelOpen) View.VISIBLE else View.GONE
    }

    /** 竖屏第 1 批：把 HUD WebView 移进舞台（上 2/3），静图藏起来。唤醒词胶囊已撤，舞台只留核心动画与四个演示快捷键。 */
    private fun moveHudWebViewToStage() {
        if (!::hudWebView.isInitialized || !::stageLayout.isInitialized) return
        if (hudWebView.parent !== stageLayout) {
            (hudWebView.parent as? android.view.ViewGroup)?.removeView(hudWebView)
            stageLayout.addView(hudWebView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        stageImageView?.visibility = View.GONE
    }

    /** 横屏：把 HUD WebView 移回根布局全屏，舞台静图恢复；设置页永远在最上面。 */
    private fun moveHudWebViewToRoot() {
        if (!::hudWebView.isInitialized || !::rootLayout.isInitialized) return
        if (hudWebView.parent !== rootLayout) {
            (hudWebView.parent as? android.view.ViewGroup)?.removeView(hudWebView)
            rootLayout.addView(hudWebView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        stageImageView?.visibility = View.VISIBLE
        settingsScroll.bringToFront()
    }

    /** 竖屏舞台动态/静态：动画=WebView 进舞台（静图藏），静态=WebView 留在舞台里藏起暂停
     * （省电）、静图显示。只管舞台本身（WebView 与静图的显隐/归属），不管 contentView
     * 与设置页；横屏不调这里。静态模式下四个演示快捷键跟着 WebView 一起没了，是对的
     * （演示要动画才能播）；切回动画用设置里的切换，齿轮在底部常驻，随时能进设置。 */
    private fun applyPortraitStage() {
        if (!::hudWebView.isInitialized || !::stageLayout.isInitialized) return
        if (JarvisPrefs.isPortraitUseStatic(this)) {
            if (hudWebView.parent !== stageLayout) {
                (hudWebView.parent as? android.view.ViewGroup)?.removeView(hudWebView)
                stageLayout.addView(hudWebView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            }
            hudWebView.visibility = View.GONE
            hudWebView.onPause()
            refreshStageImage()
            stageImageView?.visibility = View.VISIBLE
        } else {
            moveHudWebViewToStage()
            hudWebView.visibility = View.VISIBLE
            hudWebView.onResume()
            // 切回动画时状态可能在静态暂停期间变过（去重会吞掉同步），先清掉再推一次，跟横屏分支一致。
            hudLastPushedState = null
            pushHudState(JarvisAgent.currentState())
        }
    }

    /** 竖屏舞台当前模式状态行：动画 / 静态图（+用的是默认静帧还是你选的图）。 */
    private fun refreshStageModeStatus() {
        if (!::stageModeStatusText.isInitialized) return
        stageModeStatusText.text = if (JarvisPrefs.isPortraitUseStatic(this)) {
            if (JarvisPrefs.getPortraitBgUri(this).isBlank()) "竖屏舞台：静态图（默认静帧）" else "竖屏舞台：静态图（你选的图）"
        } else {
            "竖屏舞台：动画"
        }
    }

    /** 竖屏静图状态行：现在用的是默认静帧还是你选的图。 */
    private fun refreshPortraitBgStatus() {
        if (!::portraitBgStatusText.isInitialized) return
        portraitBgStatusText.text = if (JarvisPrefs.getPortraitBgUri(this).isBlank()) {
            "竖屏舞台现在用默认图（HUD 默认皮肤静帧）"
        } else {
            "竖屏舞台现在用你选的图"
        }
    }

    /** D 批·对话区背景图状态行：现在用深空渐变还是你选的图。 */
    private fun refreshDialogueBgStatus() {
        if (!::dialogueBgStatusText.isInitialized) return
        dialogueBgStatusText.text = if (JarvisPrefs.getDialogueBgUri(this).isBlank()) {
            "对话区背景现在用深空渐变（默认）"
        } else {
            "对话区背景现在用你选的图"
        }
    }

    /** 竖屏舞台动态/静态切换的唯一入口：写偏好、刷状态行、立即改舞台。
     * 正在设置页里时不直接碰 WebView（设置页关掉时 applyOrientationLayout 会统一应用）。 */
    private fun setPortraitStageMode(useStatic: Boolean) {
        JarvisPrefs.setPortraitUseStatic(this, useStatic)
        refreshStageModeStatus()
        if (!showingSettings) applyPortraitStage()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientationLayout()
        // L13：旋转后对话滑到底（Andee HistoryListView.onSizeChanged 同款兜底：尺寸变了就重取底部）。
        if (!showingSettings && ::chatScroll.isInitialized) {
            chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    // 竖屏第 3 批修正：分区横滑检测。dispatchTouchEvent 是每个触摸事件进 Activity 的第一站，
    // 在这里被动监听能看到整块竖屏；只看不拦，永远原样交给 super，所以不会打断聊天记录/
    // 面板的上下滚动，也不会干扰 WebView 点按。手势只在起点所在的分区里生效（见 trackPanelSwipe）。
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        trackPanelSwipe(ev)
        return super.dispatchTouchEvent(ev)
    }

    /** 竖屏面板重做：对话框区横滑判定。只在竖屏、非设置页时生效；横向位移 ≥60dp 且横向明显大于纵向
     * （|dx| > 2|dy|），纵向滚动不会误触发；多指触摸直接取消跟踪。只认对话框区（chatScroll 顶到
     * homePanel 底，即下 1/3，含底部输入行）的手势，起点定分区、抬手时判定：左滑开原生面板，
     * 面板开着时右滑回对话框；上 2/3（HUD 动画）不参与手势；其他方向不触发。 */
    private fun trackPanelSwipe(ev: MotionEvent) {
        if (resources.configuration.orientation != Configuration.ORIENTATION_PORTRAIT || showingSettings) {
            swipeTracking = false
            return
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeTracking = true
                swipePointerId = ev.getPointerId(0)
                swipeStartX = ev.x
                swipeStartY = ev.y
                swipeZone = swipeZoneAt(ev.rawX, ev.rawY)
                // M54：起点落在输入行（输入框/发送按钮）上时不参与面板横滑，免得在输入框里横滑误开面板。
                if (swipeZone == SWIPE_ZONE_NONE || isInInputRow(ev.rawX, ev.rawY)) swipeTracking = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> swipeTracking = false
            MotionEvent.ACTION_UP -> {
                if (!swipeTracking) return
                swipeTracking = false
                val upIndex = ev.actionIndex
                if (ev.getPointerId(upIndex) != swipePointerId) return
                val dx = ev.getX(upIndex) - swipeStartX
                val dy = ev.getY(upIndex) - swipeStartY
                if (Math.abs(dx) >= dp(60).toFloat() && Math.abs(dx) > 2f * Math.abs(dy)) {
                    if (swipeZone == SWIPE_ZONE_DIALOG && dx < 0 && !hudPanelOpen) {
                        setNativePanel(true)
                    } else if (swipeZone == SWIPE_ZONE_DIALOG && dx > 0 && hudPanelOpen) {
                        setNativePanel(false)
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> swipeTracking = false
        }
    }

    /** 竖屏面板重做：按触点的屏幕坐标判定手势起点是否在对话框区。对话框区是 chatScroll 顶到
     * homePanel 底（下 1/3，含底部输入行——它未存字段，是 homePanel 最后一个孩子、紧贴
     * chatScroll 下方）。上 2/3（HUD 动画）不是手势区，起点落在那里直接返回 NONE。 */
    private fun swipeZoneAt(rawX: Float, rawY: Float): Int {
        if (!::chatScroll.isInitialized || !::homePanel.isInitialized) return SWIPE_ZONE_NONE
        val chat = screenBounds(chatScroll)
        val home = screenBounds(homePanel)
        if (rawX >= home[0] && rawX < home[2] && rawY >= chat[1] && rawY < home[3]) return SWIPE_ZONE_DIALOG
        return SWIPE_ZONE_NONE
    }

    /** M54：触点是否落在底部输入行里（输入行收起时返回 false）。 */
    private fun isInInputRow(rawX: Float, rawY: Float): Boolean {
        if (!::inputRow.isInitialized || inputRow.visibility != View.VISIBLE) return false
        val b = screenBounds(inputRow)
        return rawX >= b[0] && rawX < b[2] && rawY >= b[1] && rawY < b[3]
    }

    /** 返回 view 在屏幕上的 [left, top, right, bottom]。 */
    private fun screenBounds(v: View): IntArray {
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return intArrayOf(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    /** 返回键：先关 HUD 里的全屏浮层（拆解库 / 流浪地球），再退演示，最后才退出 App。
     * 浮层是 WebView 里的 div，原生返回键默认不知道它，得先问 JS 有没有浮层开着。
     * M38：先同步查二级设置页是否开着，开着就先关二级页回目录，不要直接关掉整个设置；
     * 返回路径不要先走异步 JS 查询（HUD 卡顿时返回键看起来像失灵），要同步判断。 */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (showingSettings && isSettingsPageOpen()) {
            closeSettingsPage()
            return
        }
        if (::hudWebView.isInitialized && hudPageLoaded) {
            hudWebView.evaluateJavascript(
                "(function(){var h=document.getElementById('holoLib'); if(h && !h.hidden){ if(typeof holoLibClose==='function')holoLibClose(); return 'lib'; } if(window.EM_ON){ if(typeof emClose==='function')emClose(); return 'em'; } return ''; })()"
            ) { r ->
                if (r == "\"lib\"" || r == "\"em\"") return@evaluateJavascript
                backAfterOverlay()
            }
            return
        }
        backAfterDemo()
    }

    /** 浮层都关了之后再走原来的返回逻辑：横屏有演示在播先退演示，否则走返回优先级。 */
    private fun backAfterOverlay() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape && ::hudWebView.isInitialized && hudPageLoaded) {
            hudWebView.evaluateJavascript("typeof demoLive==='function'?demoLive():false") { r ->
                if (r == "true") {
                    hudWebView.evaluateJavascript("if(typeof demoExit==='function')demoExit()", null)
                } else {
                    backAfterDemo()
                }
            }
            return
        }
        backAfterDemo()
    }

    /** S26：返回优先级：设置页（二级页先回目录，再关设置）→ 原生面板（回对话）→ 输入行/键盘（收起）→ 退出。 */
    private fun backAfterDemo() {
        if (showingSettings) {
            // M38：二级设置页开着先关二级页回目录，不要直接关掉整个设置。
            if (isSettingsPageOpen()) closeSettingsPage() else toggleSettings()
            return
        }
        if (hudPanelOpen) {
            setNativePanel(false)
            return
        }
        if (showInput) {
            hideInputRow()
            return
        }
        finishBackPress()
    }

    /** M38：二级设置页是否开着（同步判断，不走异步 JS 查询）。 */
    private fun isSettingsPageOpen(): Boolean =
        ::settingsPageHost.isInitialized && settingsPageHost.visibility == View.VISIBLE

    /** onBackPressed 的默认行为抽出来：evaluateJavascript 的回调是非内联 lambda，
     * 里面不能直接写 super.xxx，改走这里。 */
    @Suppress("DEPRECATION")
    private fun finishBackPress() {
        super.onBackPressed()
    }

    // 在 HUD 自己的菜单里加四个演示按钮（点“菜单”可见，与“语音播报”同款式）。
    // 再点一次同一个演示即收起（与桌面键盘快捷键同款切换逻辑）。
    // 猛禽拆解的中文标签抄自桌面语音服务的 hologram.py（ZH['raptor']）。
    private fun injectDemoMenu() {
        hudWebView.evaluateJavascript(
            """
            (function(){
              var pop = document.getElementById('menuPop');
              if (!pop || document.getElementById('hudDemoBtns')) return;
              var sep = document.createElement('div');
              sep.style.cssText = 'height:1px;background:var(--line);margin:4px 0';
              pop.appendChild(sep);
              var box = document.createElement('div');
              box.id = 'hudDemoBtns';
              pop.appendChild(box);
              function closeMenu(){
                pop.hidden = true;
                var m = document.getElementById('btnMenu');
                if (m) m.setAttribute('aria-expanded','false');
              }
              function add(label, sub, fn){
                var b = document.createElement('button');
                b.type = 'button';
                b.innerHTML = label + '<b>' + sub + '</b>';
                b.addEventListener('click', function(){ closeMenu(); try { fn(); } catch(e){ console.warn('hud demo:', e); } });
                box.appendChild(b);
              }
              add('星舰发射', 'STARSHIP', function(){
                if (typeof SHIP !== 'undefined' && SHIP && SHIP.state.on && !SHIP.state.ending) SHIP.hide();
                else if (typeof shipCommand === 'function') shipCommand({action:'play'});
              });
              add('Roadster 悬停', 'ROADSTER', function(){
                if (typeof RD !== 'undefined' && RD && RD.state.on && !RD.state.ending) RD.hide();
                else if (typeof roadsterCommand === 'function') roadsterCommand({action:'play'});
              });
              add('Optimus 行走', 'OPTIMUS', function(){
                if (typeof OP !== 'undefined' && OP && OP.state.on && !OP.state.ending) OP.hide();
                else if (typeof optimusCommand === 'function') optimusCommand({action:'play'});
              });
              add('猛禽拆解', 'RAPTOR', function(){
                if (typeof MACH !== 'undefined' && MACH && MACH.on) { if (typeof machineHide === 'function') machineHide(); }
                else if (typeof machineCommand === 'function') machineCommand({action:'show', src:'figure-raptor.html', title:'RAPTOR 2 · 全流量分级燃烧发动机', labels:{
                  nozzle:{name:'喷管',say:'出口 1.3 米 · 甲烷冷却'},
                  downcomer:{name:'下降管与主燃料阀',say:'甲烷送进冷却夹套'},
                  controller:{name:'发动机控制器与线束',say:'7 根线缆'},
                  plumbing:{name:'管路',say:'7 根传感管汇入一块 · 9 根供给、吹扫与点火管'},
                  lox:{name:'液氧导管与主阀',say:'从泵送往预燃室'},
                  ftp:{name:'甲烷涡轮泵与富燃预燃室',say:'由富燃燃气驱动'},
                  hotgas:{name:'热燃气歧管',say:'富燃燃气送往喷注器'},
                  chamber:{name:'喷注器与主燃烧室',say:'300 bar · 不用点火器'},
                  orpb:{name:'富氧预燃室',say:'全部液氧都从这里经过'},
                  otp:{name:'液氧涡轮泵',say:'由富氧燃气驱动'},
                  gimbal:{name:'万向节与推力座',say:'把 230 吨推力传给试车台'}
                }});
              });
            })();
            """.trimIndent(),
            null
        )
    }

    // ---------- 彻底融合第 2 步：HudBridge 桥接 ----------

    /**
     * 原生 → 页面 的桥（挂为 window.JarvisBridge）。
     * 注意：@JavascriptInterface 方法跑在 WebView 的桥接线程上，不是主线程，
     * 所以凡是碰 UI / 走 Agent 的都先 main.post 回主线程。
     * 绝不返回 Key 本身：getModelInfo 只给模型 id、Key 是否已填、本地开关。
     */
    inner class HudBridge {
        @JavascriptInterface
        fun startListening() {
            main.post { JarvisAgent.triggerListenFromAssist(this@MainActivity) }
        }

        @JavascriptInterface
        fun sendText(text: String) {
            val q = text.trim()
            if (q.isEmpty()) return
            main.post { submitText(q) }
        }

        @JavascriptInterface
        fun interrupt() {
            // 只在有进行中的环节时才急停；idle 时按 Esc 不做任何事（否则在输入框里按 Esc 也会把 Agent 重置一遍）。
            main.post {
                if (JarvisAgent.currentState() != "idle") JarvisAgent.stopAll(this@MainActivity)
            }
        }

        @JavascriptInterface
        fun openSettings() {
            main.post { if (!showingSettings) toggleSettings() }
        }

        /** 打开内置浏览器（演示按钮用；任务循环走 BrowserController.open，不走这里）。 */
        @JavascriptInterface
        fun openBrowser() {
            main.post {
                val intent = android.content.Intent(this@MainActivity, BrowserActivity::class.java)
                startActivity(intent)
            }
        }

        /** 翻转原生朗读开关，返回翻转后“语音播报是否开着”（开 = 没静音）。 */
        @JavascriptInterface
        fun toggleVoice(): Boolean {
            // L27：读+写放同一把锁里做成原子翻转（桥接线程与主线程的按钮会并发翻这个开关）。
            val nextMuted = synchronized(voiceToggleLock) {
                val next = !JarvisPrefs.isMuted(this@MainActivity)
                JarvisPrefs.setMuted(this@MainActivity, next)
                next
            }
            main.post {
                if (::muteButton.isInitialized) {
                    muteButton.setImageResource(if (nextMuted) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off)
                }
            }
            return !nextMuted
        }

        /** 朗读是否开着（供页面同步“语音播报”按钮的初始文案）。 */
        @JavascriptInterface
        fun isVoiceOn(): Boolean = !JarvisPrefs.isMuted(this@MainActivity)

        /**
         * 原生模型信息（JSON 字符串）：只含模型 id、Key 是否已填、本地模型开关。
         * Key 本身绝不返回。provider 跟模型开关走（getModelMode：glm 默认 / custom / deepseek / auto；
         * auto 下聊天仍是 GLM，这里报 glm 是对的）。
         */
        @JavascriptInterface
        fun getModelInfo(): String {
            return try {
                val o = JSONObject()
                when (JarvisPrefs.getModelMode(this@MainActivity)) {
                    "custom" -> {
                        o.put("provider", "custom")
                        o.put("base_url", JarvisPrefs.getCustomBaseUrl(this@MainActivity))
                        o.put("model", JarvisPrefs.getCustomModel(this@MainActivity))
                        o.put("has_key", JarvisPrefs.getCustomKey(this@MainActivity).isNotBlank())
                    }
                    "deepseek" -> {
                        o.put("provider", "deepseek")
                        o.put("base_url", JarvisPrefs.DEEPSEEK_BASE_URL)
                        o.put("model", JarvisPrefs.DEEPSEEK_MODEL)
                        o.put("has_key", JarvisPrefs.getDeepSeekKey(this@MainActivity).isNotBlank())
                    }
                    else -> {
                        o.put("provider", "glm")
                        o.put("base_url", JarvisPrefs.GLM_BASE_URL)
                        o.put("model", JarvisPrefs.GLM_CHAT_MODEL)
                        o.put("has_key", JarvisPrefs.getCustomKey(this@MainActivity).isNotBlank())
                    }
                }
                o.put("local_enabled", JarvisPrefs.isLocalLlmEnabled(this@MainActivity))
                o.put("name", "")
                o.toString()
            } catch (e: Exception) {
                "{\"provider\":\"glm\",\"base_url\":\"\",\"model\":\"\",\"has_key\":false,\"local_enabled\":false,\"name\":\"\"}"
            }
        }
    }

    /** M37：字幕分两种（Andee HistoryListView.setLive 同款）：PARTIAL 是进行中（淡色，
     * 走 typeOut 打字行）、FINAL 是定稿（走 subsHistory 定稿行，5 秒后自动清除可见字幕，
     * 记录仍在 HUD 的 SUBS.log 里，可上下翻回看）。 */
    private enum class SubtitleKind { PARTIAL, FINAL }

    /** M37：FINAL 定稿字幕在 HUD 上停留的时间（Andee FINAL_LINGER_MS 同款）。 */
    private val finalLingerMs = 5_000L

    /** M37：设置页开着时暂存的字幕（who, text, kind），关设置后按序补推，不直接丢弃。 */
    private val pendingSubtitles = ArrayDeque<Triple<String, String, SubtitleKind>>()

    private val clearFinalSubtitleRunnable = Runnable {
        if (!::hudWebView.isInitialized || !hudPageLoaded) return@Runnable
        hudWebView.evaluateJavascript("try{sub.innerHTML=''}catch(e){}", null)
    }

    /** 把一句话推给 HUD 字幕。文本用 JSONObject.quote 转义，绝不直接拼进 JS。
     * M42：竖屏舞台的 WebView 同样在渲染，不再只限横屏推，竖屏字幕也同步。
     * M37：设置页开着时不丢弃，进队列、关设置后补推（最多留 20 条）。 */
    private fun pushHudSubtitle(who: String, text: String, kind: SubtitleKind = SubtitleKind.FINAL) {
        if (!::hudWebView.isInitialized || !hudPageLoaded) return
        if (showingSettings) {
            if (pendingSubtitles.size >= 20) pendingSubtitles.removeFirst()
            pendingSubtitles.addLast(Triple(who, text, kind))
            return
        }
        pushHudSubtitleNow(who, text, kind)
    }

    /** M37：字幕的实际推送（调用方保证不在设置页内）。PARTIAL 与 FINAL 不走同一条 JS 入口。 */
    private fun pushHudSubtitleNow(who: String, text: String, kind: SubtitleKind) {
        when (kind) {
            SubtitleKind.PARTIAL -> {
                // 进行中：typeOut 打字行（js/subtitles.js:77），逐字打出、带光标。
                hudWebView.evaluateJavascript(
                    "try{if(typeof typeOut==='function')typeOut(" + JSONObject.quote(who) + "," + JSONObject.quote(text) + ",12)}catch(e){}",
                    null
                )
            }
            SubtitleKind.FINAL -> {
                // 定稿：subsHistory 定稿行（不走 typeOut），立即渲染一次；
                // 5 秒后自动清除可见字幕。
                main.removeCallbacks(clearFinalSubtitleRunnable)
                val items = JSONArray().put(JSONObject().apply {
                    put("who", who)
                    put("en", text)
                    put("zh", "")
                    put("t", System.currentTimeMillis() / 1000)
                })
                hudWebView.evaluateJavascript(
                    "try{if(typeof subsHistory==='function')subsHistory(" + items.toString() + ");if(typeof subsRender==='function')subsRender();}catch(e){}",
                    null
                )
                main.postDelayed(clearFinalSubtitleRunnable, finalLingerMs)
            }
        }
    }

    /** M37：关设置后把暂存的字幕按序补推。 */
    private fun flushPendingSubtitles() {
        if (pendingSubtitles.isEmpty()) return
        val queued = pendingSubtitles.toList()
        pendingSubtitles.clear()
        queued.forEach { (who, text, kind) -> pushHudSubtitleNow(who, text, kind) }
    }

    /** 状态变化时推给 HUD（setState），页面加载完且设置页没开时推；横竖屏都推（竖屏舞台的 WebView 也要跟麦克风状态变）。替代已删的 500ms 轮询。
     * M41：守卫不通过时不写去重标记，否则设置页打开期间的状态变化会被记为“已推”而丢掉。 */
    private fun pushHudState(s: String) {
        if (s == hudLastPushedState) return
        if (!::hudWebView.isInitialized || !hudPageLoaded) return
        if (showingSettings) return
        hudLastPushedState = s
        hudWebView.evaluateJavascript(
            "try{if(typeof setState==='function')setState(" + JSONObject.quote(s) + ")}catch(e){}",
            null
        )
        // 第 3 步：状态变了，大脑那格的 Agent 调度也顺手刷新（不另起轮询）。
        pushHudAgents()
    }

    // ---------- 彻底融合第 3 步：面板真数据 ----------

    /** 面板总推送：日程/调度/系统状态一次推完；天气是异步，到货后单独再推一次。
     * 只在横屏且页面加载完、设置页没开时推；三个调用点：onPageFinished、切横屏、
     * onResume 回横屏。天气失败也推一版占位，不留上海假天气。 */
    private fun pushHudPanels() {
        if (!::hudWebView.isInitialized || !hudPageLoaded) return
        if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) return
        if (showingSettings) return
        val reminders = ReminderScheduler.list(this)
        pushHudSchedule(reminders)
        pushHudAgents(reminders.size)
        pushHudSys()
        fetchHudWeather()
    }

    /** 今日提醒行（原生提醒 + 今日晨报）：HUD 推送与原生竖屏面板共用同一份 rows。
     * 只取今天还没触发的提醒；晨报开着且还没到点才算；按时间排序。标题绝不能空
     * （页面 applySchedule 用 x.title || x.title_en，空标题会变成 undefined，
     * 页面的 escapeHtml(undefined) 会抛错，整个日程面板都渲染不出来）。 */
    private fun todayScheduleRows(reminders: List<Map<String, Any?>>): List<Triple<Long, String, String>> {
        val nowMs = System.currentTimeMillis()
        val dayStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val dayEnd = dayStart + 24L * 60 * 60 * 1000
        val rows = ArrayList<Triple<Long, String, String>>() // atMs, title, note
        for (r in reminders) {
            val at = (r["atMs"] as? Long) ?: continue
            if (at < dayStart || at >= dayEnd) continue
            // M48：已过去的提醒（开始 30 分钟后）不再列出。
            if (at + 30L * 60 * 1000 < nowMs) continue
            rows.add(Triple(at, (r["title"] as? String).orEmpty().ifEmpty { "提醒" }, (r["body"] as? String).orEmpty()))
        }
        if (ReminderScheduler.isBriefOn(this)) {
            val bc = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, ReminderScheduler.briefHour(this@MainActivity))
                set(Calendar.MINUTE, ReminderScheduler.briefMinute(this@MainActivity))
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            if (bc.timeInMillis > nowMs) rows.add(Triple(bc.timeInMillis, "Jarvis 晨报", "每日晨报"))
        }
        return rows.sortedBy { it.first }
    }

    /** 今日安排 + 工作汇报：todayScheduleRows 组出来的行推给 HUD；没有就推空列表——
     * 面板显示空态，6 条假日程不再留。applySchedule 会同时改写汇报的 done/total 与任务列表。 */
    private fun pushHudSchedule(reminders: List<Map<String, Any?>>) {
        val items = JSONArray()
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val rows = todayScheduleRows(reminders)
        lastScheduleRows = rows
        rows.forEach { (at, title, note) ->
            val endCal = Calendar.getInstance().apply { timeInMillis = at + 30L * 60 * 1000 }
            items.put(JSONObject().apply {
                put("start", fmt.format(Date(at)))
                put("end", fmt.format(endCal.time))
                put("title", title)
                put("note", note)
                put("done", false)
            })
        }
        hudWebView.evaluateJavascript(
            "try{if(typeof applySchedule==='function')applySchedule(" + items.toString() + ")}catch(e){}",
            null
        )
    }

    /** Agent 调度的一行：id / 状态（run=在跑，off=待命）/ 中文描述 / 进度。
     * 现在只有 HUD 推送用 computeAgentRows()（pushHudAgents），原生竖屏面板已改成
     * 音乐/天气/设备状态/日程，不再显示 Agent 调度。 */
    private data class AgentRow(val id: String, val state: String, val desc: String, val progress: Double)

    /** Agent 调度：只映射原生真实能读到的状态，读不到的不编。
     * 大脑=对话状态；后台任务=TaskLoop 是否在跑（没跑时报已安排的提醒数）；
     * 学习=长期记忆已记条数（没有“正在提取”的实时信号，所以用条数这个真值；
     * 还没取到时显示“记忆就绪”）；复盘=今日待办提醒数（有待办时“今日 N 项待复盘”，
     * 没有时“今日暂无安排”）。 */
    private fun computeAgentRows(pendingCount: Int = ReminderScheduler.list(this).size): List<AgentRow> {
        val state = JarvisAgent.currentState()
        val brainDesc = when (state) {
            "listening" -> "正在聆听"
            "thinking" -> "正在思考"
            "speaking" -> "正在说话"
            else -> "待命"
        }
        val jobsRunning = com.jarvis.app.brain.BrainRunner.isRunning()
        val jobsDesc = if (jobsRunning) "跨应用任务进行中"
            else if (pendingCount > 0) "$pendingCount 条提醒已安排"
            else "暂无后台任务"
        val learnDesc = lastMemoryCount?.let { "已记 $it 条" } ?: "记忆就绪"
        return listOf(
            AgentRow("brain", if (state == "idle") "off" else "run", brainDesc, 0.5),
            AgentRow("jobs", if (jobsRunning) "run" else "off", jobsDesc, 0.5),
            AgentRow("learn", "off", learnDesc, 0.0),
            AgentRow("review", "off", if (pendingCount > 0) "今日 $pendingCount 项待复盘" else "今日暂无安排", 0.0)
        )
    }

    /** 取长期记忆条数（LEARNING 行的真实信号）：面板打开时取一次，到货后
     * 面板还开着就重渲染一次；取不到就留 null，LEARNING 行仍显示“记忆就绪”。 */
    private fun refreshMemoryCount() {
        if (memoryCountLoading) return
        memoryCountLoading = true
        uiScope.launch {
            val n = try {
                MemoryService.getAllMemories(this@MainActivity).size
            } catch (_: Exception) {
                null
            }
            memoryCountLoading = false
            if (n != null && n != lastMemoryCount) {
                lastMemoryCount = n
                if (hudPanelOpen) renderNativePanel()
            }
        }
    }

    private fun pushHudAgents(pendingCount: Int = ReminderScheduler.list(this).size) {
        val items = JSONArray()
        computeAgentRows(pendingCount).forEach { row ->
            items.put(agentItem(row.id, row.state, row.desc, row.progress))
        }
        hudWebView.evaluateJavascript(
            "try{if(typeof agentsUpdate==='function')agentsUpdate(" +
                JSONObject().put("items", items).toString() + ")}catch(e){}",
            null
        )
    }

    private fun agentItem(id: String, state: String, desc: String, progress: Double): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("state", state)
            put("desc", desc)
            put("progress", progress)
        }

    /** 系统状态：内存、上下行、电量都是真值；CPU 没有简单可靠的接口，固定 "--"
     * （页面渲染成 "--%"）。上下行是 TrafficStats 两次推送之间的平均速率；
     * 竖屏待久了第一次切回横屏，窗口很长、速率会很小，是真平均值，下次推送就恢复。 */
    private fun pushHudSys() {
        var memPct: Int? = null
        try {
            val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                if (mi.totalMem > 0) {
                    memPct = ((1.0 - mi.availMem.toDouble() / mi.totalMem.toDouble()) * 100).toInt()
                }
            }
        } catch (_: Exception) {
        }
        val nowMs = SystemClock.elapsedRealtime()
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        var down = 0L
        var up = 0L
        if (rx >= 0 && tx >= 0) {
            if (hudLastNetMs > 0 && hudLastRxBytes >= 0 && hudLastTxBytes >= 0) {
                val dt = ((nowMs - hudLastNetMs) / 1000.0).coerceAtLeast(1.0)
                down = ((rx - hudLastRxBytes).coerceAtLeast(0) / dt).toLong()
                up = ((tx - hudLastTxBytes).coerceAtLeast(0) / dt).toLong()
            }
            hudLastRxBytes = rx
            hudLastTxBytes = tx
            hudLastNetMs = nowMs
        }
        val bm = getSystemService(BATTERY_SERVICE) as? BatteryManager
        val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = try {
            val f = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val st = f?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        } catch (_: Exception) {
            false
        }
        val o = JSONObject().apply {
            put("cpu", "--")
            if (memPct != null) put("mem", memPct) else put("mem", "--")
            put("down", down)
            put("up", up)
            if (level in 0..100) put("battery", level)
            put("charging", charging)
        }
        hudWebView.evaluateJavascript(
            "try{if(typeof sysUpdate==='function')sysUpdate(" + o.toString() + ")}catch(e){}",
            null
        )
    }

    /** 天气：结构化取数（WeatherTool.fetchStructured，Open-Meteo），城市取原生默认
     * （JarvisPrefs.getWeatherCity，默认新乡）。任何方向都取数并缓存到 lastWeatherInfo，
     * 只在横屏时才推给 HUD（pushHudWeather）；原生竖屏面板用缓存渲染。失败时缓存 null，
     * 面板显示“天气未更新”，不让上海假天气一直留在面板上。回调在 OkHttp 线程，
     * 推页面必须回主线程。M46：缓存 30 分钟过期并记取数时的城市，城市变了或过期了重新取；
     * L25：在途请求直接返回，不重复发。 */
    private fun fetchHudWeather() {
        val city = JarvisPrefs.getWeatherCity(this)
        val nowMs = System.currentTimeMillis()
        if (lastWeatherInfo != null && city == lastWeatherCity && nowMs - lastWeatherAtMs < 30L * 60 * 1000) return
        if (weatherFetching) return
        weatherFetching = true
        com.jarvis.app.data.WeatherTool.fetchStructured(city) { info ->
            main.post {
                weatherFetching = false
                lastWeatherInfo = info
                if (info != null) {
                    lastWeatherAtMs = System.currentTimeMillis()
                    lastWeatherCity = city
                }
                // 原生竖屏面板开着时，天气到货就刷新一次。
                if (hudPanelOpen) renderNativePanel()
                if (!::hudWebView.isInitialized || !hudPageLoaded) return@post
                if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) return@post
                if (showingSettings) return@post
                pushHudWeather(info)
            }
        }
    }

    private fun pushHudWeather(info: com.jarvis.app.data.WeatherTool.WeatherInfo?) {
        val o = JSONObject()
        if (info == null) {
            o.put("temp", "--")
            o.put("now", "未更新")
            o.put("city", JarvisPrefs.getWeatherCity(this))
            o.put("humidity", "--")
            val days = JSONArray()
            val todayWeek = (Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1) % 7
            for (i in 0 until 3) {
                days.put(JSONObject().apply {
                    put("week", (todayWeek + i) % 7)
                    put("day", "暂无")
                    put("low", "--")
                    put("high", "--")
                })
            }
            o.put("days", days)
        } else {
            o.put("temp", info.temp)
            o.put("now", info.now)
            o.put("city", info.city)
            o.put("humidity", info.humidity)
            val days = JSONArray()
            info.days.forEach { d ->
                days.put(JSONObject().apply {
                    put("week", d.week)
                    put("day", d.day)
                    put("low", d.low)
                    put("high", d.high)
                })
            }
            o.put("days", days)
        }
        hudWebView.evaluateJavascript(
            "try{if(typeof wxUpdate==='function')wxUpdate(" + o.toString() + ")}catch(e){}",
            null
        )
    }

    /** 对话记录进 HUD：把 ChatHistory 单例里的记录（上限 80 条）推给 subsHistory；
     * 只在页面加载完推一次。页面自己的 localStorage 会接着保存，之后的新消息走字幕推送。 */
    private fun pushHudHistory() {
        val snap = ChatHistory.snapshot()
        if (snap.isEmpty()) return
        val items = JSONArray()
        snap.forEach { e ->
            items.put(JSONObject().apply {
                put("who", if (e.role == ChatHistory.Role.USER) "you" else "jarvis")
                put("en", e.text)
                put("zh", "")
                put("t", e.ts / 1000)
            })
        }
        hudWebView.evaluateJavascript(
            "try{if(typeof subsHistory==='function')subsHistory(" + items.toString() + ")}catch(e){}",
            null
        )
    }

    // 运行时注入桥接改写（hud/ 文件一个字不改）：沿用页面自己的“联网版改写”模式
    // （live.js 在 ws 连上后改写 handle/startListen/stopListen 的做法）。
    // 改写后：说话按钮与打字走原生 HudBridge；演示版假听写、本机正则 respond()、
    // speechSynthesis 全都不再走；菜单“语音播报”改成原生朗读开关；“大脑 模型”
    // 浮层喂原生模型配置（ONBOARD.msg 的 status 入口）；Esc 键补一个原生急停，
    // 否则页面只停显示、原生还在听，状态会对不上。
    private fun injectHudBridge() {
        hudWebView.evaluateJavascript(
            """
            (function(){
              try {
                if (typeof JarvisBridge === 'undefined') return;
                if (!window.__jarvisBridgeOn) {
                  window.__jarvisBridgeOn = true;
                  handle = function(q){
                    q = (q || '').trim(); if (!q) return;
                    try { openTalk(); } catch(e){}
                    JarvisBridge.sendText(q);
                  };
                  startListen = function(){
                    try { openTalk(); } catch(e){}
                    JarvisBridge.startListening();
                  };
                  stopListen = function(){};
                  try {
                    addEventListener('keydown', function(e){
                      if (e.key === 'Escape') { try { JarvisBridge.interrupt(); } catch(err){} }
                    }, true);
                  } catch(e){}
                  var vb = document.getElementById('btnVoice');
                  if (vb) {
                    var nb = vb.cloneNode(true);
                    vb.parentNode.replaceChild(nb, vb);
                    var syncVoice = function(){
                      try {
                        var on = JarvisBridge.isVoiceOn();
                        var b = nb.querySelector('b'); if (b) b.textContent = on ? '开' : '关';
                        nb.setAttribute('aria-pressed', String(on));
                      } catch(e){}
                    };
                    nb.addEventListener('click', function(){
                      try { JarvisBridge.toggleVoice(); } catch(e){}
                      syncVoice();
                    });
                    syncVoice();
                  }
                  window.__jarvisPushModel = function(force){
                    try {
                      if (typeof ONBOARD === 'undefined') return;
                      var info = JSON.parse(JarvisBridge.getModelInfo());
                      if (!info.has_key && !force) return;
                      var presets = [];
                      if (info.provider === 'custom') {
                        presets.push({id:'custom', name:'自定义', base_url: info.base_url, model: info.model, key: true, key_url: ''});
                      } else {
                        presets.push({id:'glm', name:'GLM', base_url: info.base_url, model: info.model, key: true, key_url: ''});
                      }
                      ONBOARD.msg({kind:'status', presets: presets, configured: !!info.has_key, provider: info.provider, base_url: info.base_url, model: info.model, has_key: !!info.has_key, name: info.name || ''});
                    } catch(e){ console.warn('hud model:', e); }
                  };
                  window.__jarvisRefreshModel = function(){
                    try { var p = document.getElementById('llmPanel'); if (p && !p.hidden) return; } catch(e){}
                    window.__jarvisPushModel();
                  };
                  var pop = document.getElementById('menuPop');
                  if (pop) {
                    var btns = pop.querySelectorAll('button');
                    for (var i = 0; i < btns.length; i++) {
                      var b = btns[i];
                      if (b.textContent && b.textContent.indexOf('大脑') === 0) {
                        b.addEventListener('click', function(){ setTimeout(function(){ window.__jarvisPushModel(true); }, 60); });
                        break;
                      }
                    }
                    if (!document.getElementById('hudSettingsBtn')) {
                      var sep2 = document.createElement('div');
                      sep2.style.cssText = 'height:1px;background:var(--line);margin:4px 0';
                      pop.appendChild(sep2);
                      var sb = document.createElement('button');
                      sb.type = 'button'; sb.id = 'hudSettingsBtn';
                      sb.innerHTML = '设置<b>原生</b>';
                      sb.addEventListener('click', function(){
                        pop.hidden = true;
                        var m = document.getElementById('btnMenu');
                        if (m) m.setAttribute('aria-expanded','false');
                        try { JarvisBridge.openSettings(); } catch(e){}
                      });
                      pop.appendChild(sb);
                    }
                  }
                  // 第 3 步：出行块没有真实数据源，隐藏（不改 hud/ 文件）；面板标题也改回“天气”。
                  var trip = document.querySelector('#pWeather .trip');
                  if (trip) trip.style.display = 'none';
                  var route = document.getElementById('route');
                  if (route) route.style.display = 'none';
                  var wxH = document.querySelector('#pWeather h2');
                  if (wxH && wxH.firstChild) wxH.firstChild.textContent = '天气 ';
                }
                window.__jarvisPushModel();
              } catch(e){ console.warn('hud bridge:', e); }
            })();
            """.trimIndent(),
            null
        )
    }

    // ---------- 彻底融合第 1 步：竖屏舞台静图 ----------

    /** 舞台图：没选过用内置默认静帧；选过用图库那张（按宽度等比缩小解码，大照片不占满内存）。
     * 授权丢了或解不出来就回默认图，不报错。 */
    private fun refreshStageImage() {
        val iv = stageImageView ?: return
        val uriStr = JarvisPrefs.getPortraitBgUri(this)
        if (uriStr.isBlank()) {
            iv.setImageResource(R.drawable.hud_default_still)
            return
        }
        val uri = try {
            Uri.parse(uriStr)
        } catch (e: Exception) {
            null
        }
        if (uri == null) {
            iv.setImageResource(R.drawable.hud_default_still)
            return
        }
        uiScope.launch(Dispatchers.IO) {
            val bmp = decodeSampledBitmap(uri, 1080)
            withContext(Dispatchers.Main) {
                if (bmp != null) iv.setImageBitmap(bmp) else iv.setImageResource(R.drawable.hud_default_still)
            }
        }
    }

    // D 批·对话区背景图上的暗色罩子：纵向黑渐变，上 70% → 下 60%（第一版估值，
    // 真机看亮照片上的白字清不清晰再调）。只在有照片时用，没照片时沿用深空渐变。
    // 每次调用返回一个新的 GradientDrawable——一个 Drawable 实例不能同时挂在两个 View 上。
    private fun dialogueScrim(): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xB3000000.toInt(), 0x99000000.toInt())
        )

    // 第 99 批（用户令：设置页背景与水滴背景彻底分开）：设置页自定义背景是否在用。
    // 只读设置页自己的 key，不读水滴背景（Orilo）的 key，不看主界面风格——
    // 设置页背景跟主界面/动态水滴互不同步。字色切换与设置页背景共用这一处，别各写一份。
    private fun isSettingsCustomBgActive(): Boolean =
        JarvisPrefs.isSettingsBgCustom(this) &&
            JarvisPrefs.getSettingsCustomBgUri(this).isNotBlank()

    // 第 94 批：设置页字色跟背景走。自定义背景透出来（浅色底）时，设置页里直接
    // 贴在背景上的浅色字一律改黑（透明度保留，次字仍比主字淡）；切回深色底时从
    // tag 里的原色恢复。只扫 settingsScroll 子树，不动主界面。
    // 不动的：输入框（深底输入框，冰蓝字本来就配）、实色按钮（深紫底，白字本来就配）；
    // 只改背景为空的 TextView 与玻璃壳里的分段按钮（背景已置空）。
    // 首次扫到某行字时把原色存进 tag，之后每次都从原色换算——切回深色底原样恢复，
    // 不会把原来就是深色的字翻成白。
    private val TAG_SETTINGS_ORIG_COLOR = -0x10001

    private fun refreshSettingsTextColor() {
        if (!::settingsScroll.isInitialized) return
        val toBlack = isSettingsCustomBgActive()
        fun map(orig: Int): Int {
            if (!toBlack) return orig
            val lum = 0.299 * Color.red(orig) + 0.587 * Color.green(orig) + 0.114 * Color.blue(orig)
            return if (lum > 90) Color.argb(Color.alpha(orig), 0, 0, 0) else orig
        }
        fun walk(v: View) {
            if (v is TextView && v !is EditText && !(v is Button && v.background != null)) {
                if (v.getTag(TAG_SETTINGS_ORIG_COLOR) == null) {
                    v.setTag(TAG_SETTINGS_ORIG_COLOR, v.currentTextColor)
                }
                v.setTextColor(map(v.getTag(TAG_SETTINGS_ORIG_COLOR) as Int))
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(settingsScroll)
    }

    /** 第 99 批·设置页背景：只读设置页自己的 key，跟水滴背景彻底分开。
     * 设置页自定义在用时，设置页背景置空、自定义图从设置页自己的照片层透出来，
     * 不压黑、不加暗罩子；解不出来回深空渐变。没设设置页自定义时照片层藏起，
     * 设置页背景留给对话那路（对话照片+暗罩，或深空渐变）。
     * 第 100 批（2026-12-01 用户报：设置页换图，主界面也跟着变）：照片层是
     * 根布局上的独立层（index 3，GL 层之上），只在设置页打开时才显示——
     * 主界面上 homePanel 是透明/半透明的，照片层一亮就盖住 GL 层和对话照片，
     * 主界面跟着变同一张图。关掉设置页必须把它藏起来，只靠“设置页自定义在用”
     * 不够，还要看设置页是不是正开着。 */
    private fun refreshSettingsBackground() {
        // 背景与字色同批切换——设置页自定义透出来时字改黑，切回深色底时字恢复。
        refreshSettingsTextColor()
        val sbiv = settingsBgImageView ?: return
        if (!isSettingsCustomBgActive() || !showingSettings) {
            sbiv.visibility = View.GONE
            sbiv.setImageDrawable(null)
            // 第 101 批：设置页背景彻底分开——没设设置页自定义时，设置页只用
            // 深空渐变，不再拿对话图当底（对话图只进对话区，不进设置页）。
            settingsScroll.background = deepSpaceBackground()
            return
        }
        settingsScroll.background = null
        val uri = try {
            Uri.parse(JarvisPrefs.getSettingsCustomBgUri(this))
        } catch (e: Exception) {
            null
        }
        if (uri == null) {
            sbiv.visibility = View.GONE
            sbiv.setImageDrawable(null)
            settingsScroll.background = deepSpaceBackground()
            return
        }
        uiScope.launch(Dispatchers.IO) {
            val bmp = decodeSampledBitmap(uri, 1080)
            withContext(Dispatchers.Main) {
                // 第 100 批：解码是异步的，解完时再核对一次——用户可能在解码途中
                // 关掉了设置页，那时照片层必须保持藏起，不能又亮出来盖住主界面。
                if (bmp != null && isSettingsCustomBgActive() && showingSettings) {
                    sbiv.setImageBitmap(bmp)
                    sbiv.visibility = View.VISIBLE
                } else {
                    sbiv.visibility = View.GONE
                    sbiv.setImageDrawable(null)
                    if (isSettingsCustomBgActive() && showingSettings) {
                        settingsScroll.background = deepSpaceBackground()
                    }
                }
            }
        }
    }

    /** D 批·对话区背景图：选过用图库那张（按宽度等比缩小解码，大照片不占满内存），
     * 上面压一层暗色罩子保白字可读；没选过/授权丢了/解不出来就回深空渐变，
     * 不报错、不弹 toast。第 102 批：对话图只在贾维斯档下（全屏照片层 +
     * homePanel 暗罩子）；水滴档下水滴背景和对话框是一体的，不单独设对话图。
     * 这里再也不碰设置页背景——设置页背景由 refreshSettingsBackground()
     * 独自管，对话图不进设置页。 */
    private fun refreshDialogueBackground() {
        val iv = dialogueBgImageView ?: return
        refreshSettingsBackground()
        // 第 93 批（用户令：自定义背景不压黑）已由 refreshSettingsBackground 接管：
        // 设置页自定义在用时设置页背景置空透出自己的图，这里不再读水滴背景的 key。
        val uriStr = JarvisPrefs.getDialogueBgUri(this)
        if (uriStr.isBlank()) {
            iv.visibility = View.GONE
            iv.setImageDrawable(null)
            // Orilo 档下 homePanel 背景由 applyMainStyle 置空（透出流动底），这里别盖回去。
            if (!JarvisPrefs.isOriloStyle(this)) homePanel.background = deepSpaceBackground()
            return
        }
        val uri = try {
            Uri.parse(uriStr)
        } catch (e: Exception) {
            null
        }
        if (uri == null) {
            iv.visibility = View.GONE
            iv.setImageDrawable(null)
            // Orilo 档下 homePanel 背景由 applyMainStyle 置空（透出流动底），这里别盖回去。
            if (!JarvisPrefs.isOriloStyle(this)) homePanel.background = deepSpaceBackground()
            return
        }
        uiScope.launch(Dispatchers.IO) {
            val bmp = decodeSampledBitmap(uri, 1080)
            withContext(Dispatchers.Main) {
                if (bmp != null) {
                    iv.setImageBitmap(bmp)
                    // Orilo 档下整页是流动液态玻璃底（根布局全屏层，盖在照片层之上），
                    // 照片不显示、homePanel 背景置空，免得暗罩子压住流动底。
                    if (JarvisPrefs.isOriloStyle(this@MainActivity)) {
                        iv.visibility = View.GONE
                    } else {
                        iv.visibility = View.VISIBLE
                        homePanel.background = dialogueScrim()
                    }
                } else {
                    iv.visibility = View.GONE
                    iv.setImageDrawable(null)
                    // Orilo 档下 homePanel 背景由 applyMainStyle 置空（透出流动底），这里别盖回去。
                    if (!JarvisPrefs.isOriloStyle(this@MainActivity)) homePanel.background = deepSpaceBackground()
                }
            }
        }
    }

    private fun decodeSampledBitmap(uri: Uri, reqWidth: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            val w = bounds.outWidth
            while (w / sample > reqWidth) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (e: Exception) {
            null
        }
    }

    // ---------- 对话气泡流 ----------

    // 方案 A·底色：HUD 默认皮肤自己的深蓝黑——bg #020509（RGB 2,5,9）从上往下微微
    // 过渡到 pnl #040C12（RGB 4,12,18）的纵向实色渐变，两个色值 alpha 都是 FF、不透明。
    // 纯黑吃掉了液态玻璃的高光边、微透底色与外投影（黑底上什么都衬不出来）；换成 HUD
    // 自己的底色，舞台（WebView 底色 #020509）与对话区接缝消失。每次调用返回一个新的
    // GradientDrawable——一个 Drawable 实例不能同时挂在两个 View 上。
    private fun deepSpaceBackground(): GradientDrawable =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0xFF020509.toInt(), 0xFF040C12.toInt())
        )

    private fun buildChatPanel() {
        chatList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        chatScroll = ScrollView(this).apply {
            // 方案 A·底色：这里不再自己涂底色——改透明，透出 homePanel 上那条
            // #020509→#040C12 纵向渐变。原来涂纯黑是为了“与上面统一”，但 HUD 默认
            // 皮肤的底色根本不是纯黑（bg #020509），纯黑还把玻璃的高光边与微透底色
            // 全吃掉了。气泡自己的玻璃质感不动，只改背后的底色。
            background = null
            addView(chatList)
        }
        // C14：问候语不在这里加——onCreate 末尾的 renderHistoryBubbles() 按 ChatHistory
        // 单例渲染，记录为空时才放问候语（记进单例，下次从落盘读回，不重复）。
    }

    // ---------- 原生竖屏面板（下 1/3） ----------
    // 用户确认的设计：默认是对话框；左滑在下 1/3（对话区）触发，面板就在下 1/3 里；
    // 上 2/3（HUD 动画）不动、不换。面板里从上往下是 Agent 调度 / 工作汇报 / 天气 / 日程，
    // buildBottomPanel()（输入行+麦克风行）始终可见，是面板里最下面的对话区，面板里能直接说话。
    // 四块内容全部用原生已有的数据（computeAgentRows / todayScheduleRows / lastWeatherInfo），
    // 不读 HUD 的 DOM、不编假数据。样式跟原生对话区一致：深色底、浅色字，不加半透明大面积背景。

    /** 周几（0=周日…6=周六），与 HUD 的 WD 数组一致（hud/js/creator.js）。 */
    private val WEEK_NAMES = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

    private fun buildNativePanel() {
        panelList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        panelScroll = ScrollView(this).apply {
            // 方案 A·底色：与 chatScroll 一样改透明，透出 homePanel 的渐变（见 chatScroll）。
            background = null
            addView(panelList)
            visibility = View.GONE
        }
    }

    /** 原生面板开合的唯一入口：开时 chatScroll 藏、panelScroll 显并渲染一次；
     * 关时反过来，对话记录滑到底。stageLayout（上 2/3）不做任何改动。 */
    private fun setNativePanel(open: Boolean) {
        // Orilo 第 1 批：Orilo 里没有左滑面板，打开请求直接忽略。
        if (JarvisPrefs.isOriloStyle(this)) return
        if (open == hudPanelOpen) return
        hudPanelOpen = open
        if (open) {
            // 天气按缓存 TTL/城市自己判断要不要重新取（M46），这里每次开面板都问一次，不贵。
            fetchHudWeather()
            // LEARNING 行的记忆条数每次打开面板都重新取一次，保持新鲜。
            refreshMemoryCount()
            renderNativePanel()
            chatScroll.visibility = View.GONE
            panelScroll.visibility = View.VISIBLE
            panelScroll.post { panelScroll.fullScroll(View.FOCUS_UP) }
        } else {
            panelScroll.visibility = View.GONE
            chatScroll.visibility = View.VISIBLE
            chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        }
        refreshSettingsGear()
    }

    /** 原生面板内容重渲染：每次都现算（天气读缓存、设备状态现读现算、
     * 日程读当天提醒），所以状态变了、提醒改了、天气到货了，面板都能跟上。
     * 顺序是用户定的：天气、设备实时状态、日程、文件。音乐区已删（用户用系统播放器）；
     * Agent 调度（BRAIN/JOBS/LEARNING/REVIEW）与工作汇报也已删（用户不用）；
     * HUD 那边仍用 computeAgentRows 推送，不受影响。 */
    private fun renderNativePanel() {
        if (!::panelList.isInitialized) return
        // M47：全量重建前记下滚动位置，重建完恢复，面板开着时状态变化不再把用户顶回顶部。
        val savedScrollY = if (::panelScroll.isInitialized) panelScroll.scrollY else 0
        lastScheduleRows = todayScheduleRows(ReminderScheduler.list(this))
        panelList.removeAllViews()
        // 1. 天气
        panelList.addView(panelSectionTitle("天气"))
        val info = lastWeatherInfo
        if (info == null) {
            panelList.addView(panelLine("天气未更新"))
        } else {
            panelList.addView(weatherNowView(info))
            info.days.take(3).forEachIndexed { i, d ->
                val label = when (i) {
                    0 -> "今天"
                    1 -> "明天"
                    else -> WEEK_NAMES[d.week % 7]
                }
                panelList.addView(forecastRowView(label, d.day, d.low, d.high))
            }
        }
        // 2. 设备实时状态（打开面板时现读现算）
        panelList.addView(panelSectionTitle("设备实时状态"))
        renderDeviceStatusSection()
        // 3. 日程
        panelList.addView(panelSectionTitle("日程"))
        if (lastScheduleRows.isEmpty()) {
            panelList.addView(panelLine("今天还没有安排"))
        } else {
            renderScheduleRows(lastScheduleRows)
        }
        // 4. 文件（2026-11-14）：附件入口放这里，不占麦克风行（铅笔旁会跟设置齿轮冲突）。
        panelList.addView(panelSectionTitle("文件"))
        val attachedName = AttachStore.name
        if (attachedName != null) {
            panelList.addView(panelLine("已添加：$attachedName，等你提问"))
        }
        panelList.addView(btn("添加文件") { openAttachPicker() })
        if (::panelScroll.isInitialized && savedScrollY > 0) {
            panelScroll.post { panelScroll.scrollTo(0, savedScrollY) }
        }
    }



    /** 设备实时状态区：三个并排格子（电量 / 网络 / 存储），打开面板时现读现算。
     * 读数逻辑与语音版（DeviceCommands）共用同一份，不各写一套。 */
    private fun renderDeviceStatusSection() {
        val battery = com.jarvis.app.command.DeviceCommands.batteryInfo(this)
        val network = com.jarvis.app.command.DeviceCommands.networkType(this)
        val storage = com.jarvis.app.command.DeviceCommands.storageInfo(this)
        panelList.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(4))
            // 电量格
            addView(deviceStatCell(
                label = "电量",
                value = battery?.let { "${it.first}%" } ?: "—",
                sub = battery?.let { if (it.second) "充电中" else "未充电" } ?: "读不到",
                frac = battery?.let { it.first / 100f },
                color = HudPalette.AQUA
            ))
            // 网络格
            addView(deviceStatCell(
                label = "网络",
                value = network,
                sub = when (network) {
                    "WiFi" -> "已连接"
                    "移动数据" -> "使用流量"
                    "未联网" -> "没有连接"
                    else -> ""
                },
                frac = null,
                color = HudPalette.AQUA
            ))
            // 存储格
            addView(deviceStatCell(
                label = "存储",
                value = storage?.let {
                    "${String.format(java.util.Locale.US, "%.1f", it.first)} GB 可用"
                } ?: "—",
                sub = storage?.let {
                    "共 ${String.format(java.util.Locale.US, "%.0f", it.second)} GB"
                } ?: "读不到",
                frac = storage?.let { (1.0 - it.first / it.second).toFloat() },
                color = 0xFFFFAE6B.toInt()
            ))
        })
    }

    /** 设备状态格子：标签 + 大数字 + 副说明 +（可选）一条用量条。三个格子等宽并排。 */
    private fun deviceStatCell(
        label: String, value: String, sub: String, frac: Float?, color: Int
    ): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        }
        addView(TextView(this@MainActivity).apply {
            text = label
            textSize = 12f
            setTextColor(0xB3FFFFFF.toInt())
        })
        addView(TextView(this@MainActivity).apply {
            text = value
            textSize = 16f
            setTextColor(HudPalette.ICE)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, dp(2))
        })
        addView(TextView(this@MainActivity).apply {
            text = sub
            textSize = 12f
            setTextColor(0x99FFFFFF.toInt())
        })
        if (frac != null) {
            addView(progressBar(frac, color).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(4)).apply {
                    topMargin = dp(6)
                }
            })
        }
    }


    /** 日程行：时间段（固定宽）+ 内容列（标题，备注另起灰字行）；按 panels.js 里 schedInfo 的
     * 办法标出当前进行中与下一项（每项 30 分钟，pushHudSchedule 里 end = start + 30 分钟）。
     * 进行中的标题用青色，其余近白。 */
    private fun renderScheduleRows(rows: List<Triple<Long, String, String>>) {
        val nowMs = System.currentTimeMillis()
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val curIdx = rows.indexOfFirst { (at, _, _) -> nowMs >= at && nowMs < at + 30L * 60 * 1000 }
        val nextIdx = rows.indexOfFirst { (at, _, _) -> at > nowMs }
        rows.forEachIndexed { i, (at, title, note) ->
            val isCur = i == curIdx
            val isNext = i == nextIdx
            val mark = when {
                isCur -> " · 进行中"
                isNext -> " · 下一项"
                else -> ""
            }
            panelList.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(5), 0, dp(5))
                addView(TextView(this@MainActivity).apply {
                    text = "${fmt.format(Date(at))}–${fmt.format(Date(at + 30L * 60 * 1000))}"
                    textSize = 12f
                    setTextColor(if (isCur) HudPalette.AQUA else 0x99FFFFFF.toInt())
                    maxLines = 1
                    layoutParams = LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT)
                })
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    addView(TextView(this@MainActivity).apply {
                        text = "$title$mark"
                        textSize = 14f
                        setTextColor(if (isCur) HudPalette.AQUA else HudPalette.ICE)
                    })
                    if (note.isNotEmpty()) addView(TextView(this@MainActivity).apply {
                        text = note
                        textSize = 12f
                        setTextColor(0x99FFFFFF.toInt())
                        setPadding(0, dp(2), 0, 0)
                    })
                })
            })
        }
    }

    /** 区块标题：左边一条 3dp 青色竖条 + 标题字（13sp 70% 白），与 HUD 面板的标题样式呼应。 */
    private fun panelSectionTitle(text: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(14), 0, dp(4))
        addView(View(this@MainActivity).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(HudPalette.AQUA)
            }
        }, LinearLayout.LayoutParams(dp(3), dp(14)))
        addView(TextView(this@MainActivity).apply {
            this.text = text
            textSize = 13f
            setTextColor(0xB3FFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            }
        })
    }

    private fun panelLine(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(HudPalette.ICE)
        setPadding(0, dp(3), 0, dp(3))
    }




    /** 横向细进度条：底轨半透白，填充按 fraction 占宽；fraction=0 时只剩底轨。 */
    private fun progressBar(fraction: Float, color: Int): View {
        val f = fraction.coerceIn(0f, 1f)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(0x33FFFFFF)
            }
            addView(View(this@MainActivity).apply {
                background = GradientDrawable().apply { setColor(color) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, f))
            if (f < 1f) {
                addView(View(this@MainActivity), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f - f))
            }
        }
    }


    /** 天气字 → 文字符号（与 panels.js 的 wxKind 同一套映射）：晴 ☀、多云/阴 ☁、雨 ☂、雪 ❄、雾/霾 ☁。 */
    private fun wxGlyph(word: String): String = when {
        word.contains("雪") -> "❄"
        word.contains("雨") -> "☂"
        word.contains("晴") -> if (word.contains("云")) "☁" else "☀"
        else -> "☁"
    }

    /** 当前天气行：天气小图标 + 城市 + 温度 + 天气字 + 湿度。 */
    private fun weatherNowView(info: com.jarvis.app.data.WeatherTool.WeatherInfo): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            addView(TextView(this@MainActivity).apply {
                text = wxGlyph(info.now)
                textSize = 20f
                setTextColor(0xFFFFC27A.toInt())
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
            })
            addView(TextView(this@MainActivity).apply {
                text = "${info.city} ${info.temp}° · ${info.now} · 湿度 ${info.humidity}%"
                textSize = 14f
                setTextColor(HudPalette.ICE)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
    }

    /** 预报行：今天/明天/后天 + 天气字 + 低温/高温；单行、行高留够，不互相挤、不被截断。 */
    private fun forecastRowView(label: String, day: String, low: String, high: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
            minimumHeight = dp(28)
            addView(TextView(this@MainActivity).apply {
                text = label
                textSize = 14f
                setTextColor(HudPalette.ICE)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(dp(56), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            addView(TextView(this@MainActivity).apply {
                text = day
                textSize = 14f
                setTextColor(0xCCFFFFFF.toInt())
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(this@MainActivity).apply {
                text = "$low°/$high°"
                textSize = 14f
                setTextColor(HudPalette.ICE)
                maxLines = 1
                gravity = Gravity.END
            })
        }
    }

    /** M36：气泡带角色/时间头（Andee HistoryListView 同款：我 · 15:31 / 助手 · 15:31），
     * 正文 maxLines = 6 + ellipsize = END（长回答只露前 6 行，不再是无界整段）。
     * C14：record=true 时同时推 HUD 字幕并记进 ChatHistory 单例（落盘）；从单例重建
     * 气泡时 record=false，只渲染不重复记、不重复推字幕；重建时传 ts=存过的时间戳，
     * 气泡显示原来时间（否则重建会把全部气泡重标成当时时间），新消息不传 ts，取当前时间。 */
    private fun addBubble(text: String, mine: Boolean, record: Boolean = true, ts: Long = 0L) {
        // 心情标记（如 [calm]）是模型按提示词加的语气标记：不显示、不朗读、不记历史。
        // 只剥助手回复，用户原文不动；语音路已在 JarvisAgent 里剥过，这里再剥是空操作。
        val cleanText = if (mine) text else SpeechMood.parse(text).text
        val color = HudPalette.colorFor(JarvisAgent.currentState())
        // Orilo 第 6 批：新消息同步到 Orilo 对话区（每条消息一个玻璃气泡；助手的新回复打字机打进气泡正文）。
        // 只跟新消息（record=true 且不在重建中）；重建气泡时对话区由 refreshOriloChat 全量重建。
        if (record && !rebuildingBubbles && ::oriloChatList.isInitialized && JarvisPrefs.isOriloStyle(this)) {
            if (mine) {
                oriloChatList.addView(oriloChatBubble(cleanText, true).first)
                if (oriloChatList.childCount > 100) oriloChatList.removeViewAt(0)
                scrollOriloChatToBottom()
            } else {
                typeOriloChat(cleanText)
            }
        }
        // 重建气泡时调用方传存过的时间戳（ChatHistory.Entry.ts）；新消息不传，取当前时间。
        val showTs = if (ts != 0L) ts else System.currentTimeMillis()
        val headText = (if (mine) "我" else "助手") + " · " +
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(showTs))
        // 内容列：两行文字（用户/助手共用；内边距与原来气泡一字不差）。
        val headView = TextView(this).apply {
            this.text = headText
            textSize = 11f
            setTextColor(0xB3FFFFFF.toInt())
        }
        val bodyView = TextView(this).apply {
            this.text = cleanText
            textSize = 15.5f
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(HudPalette.ICE)
            // M36：正文最多 6 行，超出截断（Andee HistoryListView 同款）。
            maxLines = 6
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, 0)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(headView)
            addView(bodyView)
        }
        // 气泡在 chatList 里的位置与尺寸：两边共用，与旧版一字不差。
        val bubbleLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = if (mine) Gravity.END else Gravity.START
            topMargin = dp(6); bottomMargin = dp(6)
            marginStart = if (mine) dp(48) else 0
            marginEnd = if (mine) 0 else dp(48)
        }
        // 真液态玻璃第 4 批：用户气泡也改走 LiquidGlassView 包裹（参数与第 1 批
        // 助手气泡同一套）；逐角圆角是助手气泡的镜像（左上 18、右上 4、其余 18）。
        // 状态色改走 glassTint（主色 38%，正好在库的 20–40% 参考范围里）：透镜管线
        // 把它当有色介质处理，折射/色散都保留；旧的 30% 次色没有染色槽、就此丢掉——
        // 现在是单色平染，不再是双色对角渐变。
        val bubble: View = if (mine) {
            LiquidGlassView(this).apply {
                setCornerRadii(dp(18).toFloat(), dp(4).toFloat(), dp(18).toFloat(), dp(18).toFloat())
                material = GlassMaterial.CLEAR
                refractionHeight = 80f
                bevelWidth = 32f
                dispersionStrength = 0.05f
                enableSensorHighlight = true
                enablePressEffect = false
                enableDynamicBackground = true
                backdropSource = rootLayout
                // 第 86 批（用户令：经典对话框玻璃不要压黑）：主色染色保留，但颜色
                // 先往白里提 50% 再染（HudPalette.lerp），亮度抬起来，状态色相还在。
                glassTint = HudPalette.withAlpha(HudPalette.lerp(color, Color.WHITE, 0.5f), 0.38f)
                addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                layoutParams = bubbleLp
            }
        } else {
            LiquidGlassView(this).apply {
                // 逐角圆角（顺序：左上、右上、右下、左下），与旧版气泡一字不差。
                setCornerRadii(dp(4).toFloat(), dp(18).toFloat(), dp(18).toFloat(), dp(18).toFloat())
                // 材质 CLEAR：弱模糊 + 固定压暗层（白字在亮照片上仍可读）。
                // 第 86 批（用户令：经典对话框玻璃不要压黑）：注释里写的“底染白 8%”
                // 代码里从来没有，助手气泡一直是裸 CLEAR、压暗层全吃。加白 20% 提亮
                // （第 82 批底栏钮同款、真机验证过）。自适应染色不开（CLEAR 本来也不用）。
                material = GlassMaterial.CLEAR
                // 收敛的折射/色散数值（第一版估值，真机验收再调）：默认值折射 160px、
                // 斜面 48px、色散 0.10 都偏强；气泡矮，adaptiveLensScale 还会再钳一档。
                refractionHeight = 80f
                bevelWidth = 32f
                dispersionStrength = 0.05f
                // 重力感应高光（demo 里那个跟着倾斜走的亮边）；气泡不可点，按压效果关掉。
                enableSensorHighlight = true
                enablePressEffect = false
                // 聊天会滚动：背景必须每帧重采，否则滚起来玻璃冻住。背景来源定死根布局
                // （祖先）：直接父容器 chatList 自己没背景，采它只能采到别的气泡；
                // 采根布局才把照片/罩子/紫渐变/别的气泡都采进来（见 BackdropCapture）。
                enableDynamicBackground = true
                backdropSource = rootLayout
                // 第 86 批：加白 20% 提亮（见上面注释）。
                glassTint = HudPalette.withAlpha(Color.WHITE, 0.20f)
                addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
                layoutParams = bubbleLp
            }
        }
        chatList.addView(bubble)
        // M40：气泡数上限 100 条，超了从顶部移除旧气泡（视图上限，与 ChatHistory 的 80 条记录上限是两套数，不混在一起）。
        if (chatList.childCount > 100) chatList.removeViewAt(0)
        // 彻底融合第 1 步：竖屏不要任何动效——新消息滑入动画已删，气泡直接出现。
        // M40：只有用户已在底部附近时才自动滑到底，否则只在底部提示“有新消息”，不抢滚动位置。
        chatScroll.post {
            val nearBottom = chatScroll.scrollY + chatScroll.height >= chatList.height - dp(120)
            if (nearBottom) {
                chatScroll.fullScroll(View.FOCUS_DOWN)
                if (::detailView.isInitialized && detailView.text.toString() == "↓ 有新消息") detailView.text = ""
            } else if (::detailView.isInitialized) {
                detailView.text = "↓ 有新消息"
            }
        }
        if (!record) return
        // 第 2 步：气泡同时推给 HUD 字幕（见 onCreate 注释——这是两条路的唯一汇合点）。
        pushHudSubtitle(if (mine) "you" else "jarvis", cleanText)
        // 第 3 步：对话记进 ChatHistory 单例（每次 add 后落盘，上限 80 条 / 4000 字）。
        if (mine) ChatHistory.addUser(cleanText) else ChatHistory.addAssistant(cleanText)
    }

    /** 设置里「清空对话」：只清对话框气泡，回到刚打开时的问候语；长期记忆库不受影响。 */
    private fun clearChat() {
        if (!::chatList.isInitialized) return
        chatList.removeAllViews()
        // 第 3 步：对话记录也清掉（下面 addBubble 会把问候语重新记进去），
        // 否则下次页面加载还会把清掉之前的对话推回 HUD 字幕记录。
        ChatHistory.clear()
        addBubble("你好，先生。我是 Jarvis，打字发消息或点麦克风说话都行。", mine = false)
        refreshOriloChat() // 对话区同步清空，只留问候语。
    }

    // ---------- 显示方式一批：工具调用轨迹行 + 审批确认卡 ----------

    /** 工具调用轨迹行：只显示最新一行。最终回复/新一轮开始时清掉（见 onCreate 里的注册）。颜色跟档走：水滴档背景是亮的，用黑 38%；经典档背景是暗的，用白 38%。 */
    private fun showTraceLine(text: String) {
        if (!::traceView.isInitialized) return
        traceView.setTextColor(if (JarvisPrefs.isOriloStyle(this)) 0x61000000.toInt() else 0x61FFFFFF.toInt())
        traceView.text = text
        traceView.visibility = View.VISIBLE
    }

    private fun clearTraceLine() {
        if (!::traceView.isInitialized) return
        traceView.text = ""
        traceView.visibility = View.GONE
    }

    /** 确认卡里要改的控件：决议落定时改标题、禁用两个钮。 */
    private class ApprovalCardViews(val title: TextView, val approve: Button, val deny: Button)

    /**
     * 审批确认卡（FoneClaw 确认卡）：ASK 工具调用时大脑把请求递过来，这里在
     * 对话里插一张卡——工具动作 + 模型叫的名字 + 风险 + 脱敏后的参数，同意/
     * 拒绝两个钮。点按结果回填给等着的大脑（ApprovalRequest.resolve）；
     * 卡片留在对话里当一条已决记录，不进 ChatHistory、不推 HUD 字幕、不朗读。
     * 经典档插 chatList，Orilo 档插 oriloChatList；卡片必让用户看到，所以
     * 不管用户滚到哪都滑到底（与 addBubble 的“只在底部附近才滑”不同）。
     */
    private fun showApprovalCard(req: ApprovalRequest): Boolean {
        if (isFinishing || isDestroyed) {
            // 界面已经没了：当成取消，让大脑不等满超时。
            req.resolve(ApprovalRequest.Outcome.CANCELLED)
            return false
        }
        val orilo = JarvisPrefs.isOriloStyle(this)
        if ((orilo && !::oriloChatList.isInitialized) || (!orilo && !::chatList.isInitialized)) {
            req.resolve(ApprovalRequest.Outcome.CANCELLED)
            return false
        }
        pendingApproval = req
        // 颜色跟档走：水滴档对话是黑字直接印在亮背景上，卡用白底黑字；经典档
        // 背景是暗的，卡用白 20% 底白字（与经典气泡同款）。
        val titleColor = if (orilo) Color.BLACK else Color.WHITE
        val subColor = if (orilo) 0xB3000000.toInt() else 0xB3FFFFFF.toInt()
        val cardColor = if (orilo) 0xD9FFFFFF.toInt() else 0x33FFFFFF.toInt()
        val titleView = TextView(this).apply {
            text = "确认执行：${req.title}"
            textSize = 15f
            setTextColor(titleColor)
        }
        val subView = TextView(this).apply {
            text = "${req.toolName} · ${req.riskLabel}"
            textSize = 11f
            setTextColor(subColor)
            setPadding(0, dp(4), 0, 0)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(cardColor)
                cornerRadius = dp(12).toFloat()
            }
            addView(titleView)
            addView(subView)
            if (req.paramsSummary.isNotEmpty()) {
                addView(TextView(this@MainActivity).apply {
                    text = req.paramsSummary
                    textSize = 12f
                    setTextColor(subColor)
                    setPadding(0, dp(6), 0, 0)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
        }
        val approveBtn = Button(this).apply {
            text = "同意"
            textSize = 14f
            setOnClickListener { req.approve() }
        }
        val denyBtn = Button(this).apply {
            text = "拒绝"
            textSize = 14f
            setOnClickListener { req.deny() }
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
            addView(
                approveBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(4)
                },
            )
            addView(
                denyBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                },
            )
        }
        card.addView(btnRow)
        card.tag = ApprovalCardViews(titleView, approveBtn, denyBtn)
        // 决议从哪条线来都标卡：用户点按（主线程）或超时/取消（大脑循环线程，
        // 这里转回主线程再碰 View）。
        req.onResolved = { outcome -> runOnUiThread { markApprovalDecided(card, req, outcome) } }
        val list = if (orilo) oriloChatList else chatList
        list.addView(
            card,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6); bottomMargin = dp(6) },
        )
        if (orilo) scrollOriloChatToBottom()
        else if (::chatScroll.isInitialized) chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        return true
    }

    /** 确认卡已决：改标题、禁用两个钮。Activity 已销毁时不碰 View。 */
    private fun markApprovalDecided(card: View, req: ApprovalRequest, outcome: ApprovalRequest.Outcome) {
        if (isDestroyed || isFinishing) return
        if (pendingApproval === req) pendingApproval = null
        val views = card.tag as? ApprovalCardViews ?: return
        views.title.text = when (outcome) {
            ApprovalRequest.Outcome.APPROVED -> "✓ 已同意：${req.title}"
            ApprovalRequest.Outcome.DENIED -> "✗ 已拒绝：${req.title}"
            ApprovalRequest.Outcome.TIMEOUT -> "已超时，未执行：${req.title}"
            ApprovalRequest.Outcome.CANCELLED -> "已取消，未执行：${req.title}"
        }
        views.approve.isEnabled = false
        views.deny.isEnabled = false
        views.approve.alpha = 0.5f
        views.deny.alpha = 0.5f
    }

    /** S23：只有 submitText 受理成功后才清输入框；被上一条占用时文字保留，并提示稍等。 */
    /** 附件（2026-11-14）：弹系统文件选择器，任意类型；拿持久授权，下次打开还能读。 */
    private fun openAttachPicker() {
        try {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_PICK_ATTACH_FILE)
        } catch (e: Exception) {
            toast("打不开文件选择器：${e.message}")
        }
    }

    /**
     * 附件（2026-11-14）：读选中的文件，存进 AttachStore，等下一句提问一起发给模型。
     * 图片压到最长边 1024 再转 JPEG 发视觉；文本最多取 2 万字；其他类型先不支持，直说。
     */
    private fun handleAttachUri(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            // 拿不到持久授权也先用着：本次能读，下次打开可能失效。
        }
        uiScope.launch(Dispatchers.IO) {
            try {
                var displayName: String? = null
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) displayName = c.getString(0)
                }
                val name = displayName ?: uri.lastPathSegment ?: "文件"
                val mime = contentResolver.getType(uri) ?: ""
                val ext = name.substringAfterLast('.', "").lowercase()
                val textExts = setOf("txt", "md", "markdown", "csv", "json", "log", "xml", "yaml", "yml", "ini", "properties", "srt", "vtt")
                val imageExts = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")
                when {
                    mime.startsWith("image/") || ext in imageExts -> {
                        val b64 = readImageAsJpegB64(uri) ?: throw IllegalStateException("图片解不开")
                        AttachStore.putImage(name, b64)
                        AuditLog.append(this@MainActivity, "附件", name, "已添加图片，等提问")
                        withContext(Dispatchers.Main) { addBubble("已添加图片：$name，问我吧", mine = false) }
                    }
                    mime.startsWith("text/") || mime == "application/json" || ext in textExts -> {
                        val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                        if (raw.isBlank()) {
                            withContext(Dispatchers.Main) { toast("文件是空的，没内容可读") }
                        } else {
                            val clipped = raw.take(AttachStore.MAX_TEXT_CHARS)
                            AttachStore.putText(name, clipped)
                            AuditLog.append(this@MainActivity, "附件", name, "已添加文本 ${clipped.length} 字，等提问")
                            withContext(Dispatchers.Main) {
                                val more = if (raw.length > clipped.length) "（只取了前 ${clipped.length} 字）" else ""
                                addBubble("已添加文件：$name（${clipped.length} 字）$more，问我吧", mine = false)
                            }
                        }
                    }
                    else -> withContext(Dispatchers.Main) { toast("还读不了这种文件，先支持文本和图片") }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast("文件没读成：${e.message}") }
            }
        }
    }

    /** 附件：图片按最长边 1024 等比压，再转 JPEG 85 发视觉（askVision 要的就是 JPEG base64）。 */
    private fun readImageAsJpegB64(uri: Uri): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / sample > 1024) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun sendChat() {
        val text = chatInput.text.toString().trim()
        if (text.isEmpty()) return
        if (submitText(text)) chatInput.text.clear()
    }

    /** M34：发送中要禁用输入——输入框和“发送”按钮一起置灰/禁用（不只是 toast 一句就返回）。
     * 所有 chatInFlight 赋值都走这里；回调可能在后台线程，UI 切换回主线程做。 */
    private fun setChatInFlight(inFlight: Boolean) {
        chatInFlight = inFlight
        if (Looper.myLooper() == Looper.getMainLooper()) updateChatInputEnabled()
        else main.post { updateChatInputEnabled() }
    }

    private fun updateChatInputEnabled() {
        if (!::chatInput.isInitialized) return
        val enabled = !chatInFlight
        chatInput.isEnabled = enabled
        chatInput.alpha = if (enabled) 1f else 0.5f
        sendButton?.let {
            it.isEnabled = enabled
            it.alpha = if (enabled) 1f else 0.5f
        }
    }

    /** 打字与 HUD 桥接共用的提交入口（第 2 步抽出来）：记忆拦截→本地指令→天气→记忆注入→本地/云端。
     * 行为与原来 sendChat 里那段一字不差，只是入口从输入框改成参数。
     * 返回是否受理：空串或上一条还在回时返回 false（S23/S24，入口被拒时给提示）。 */
    private fun submitText(text: String): Boolean {
        val q = text.trim()
        if (q.isEmpty()) return false
        if (chatInFlight) {
            toast("上一条还在回，稍等")
            return false
        }
        setChatInFlight(true)
        chatFlightSeq++
        val mySeq = chatFlightSeq
        addBubble(q, mine = true)
        // 批三：打字对话与语音同路——先拦截显式记忆指令，未命中再带长期记忆提问。
        uiScope.launch {
            // S24：try/finally 兜底，launch 体内任何环节抛异常都不会把 chatInFlight 永久锁死。
            // 天气分支例外：回答还在 OkHttp 回调里，finally 提前放行会让下一条与它重叠，
            // 所以那条分支把 releaseInFinally 置 false，改由回调自己清标志。
            var releaseInFinally = true
            try {
                val ack = MemoryService.processExplicitMemory(this@MainActivity, q)
            if (ack != null) {
                setChatInFlight(false)
                addBubble(ack, mine = false)
                speakReplyIfEnabled(ack)
                return@launch
            }
            // 批八：打字路径与语音同路过本地指令层（打电话/打开应用），命中直接办、回执进气泡不朗读。
            // 注意：speak 必须显式传参，不能写尾随 lambda——尾随 lambda 会被当成最后一个参数 runJs。
            if (com.jarvis.app.command.LocalCommands.tryHandle(
                    this@MainActivity, q,
                    speak = { reply -> runOnUiThread { addBubble(reply, mine = false) } },
                    runJs = { js -> runOnUiThread { hudWebView.evaluateJavascript(js, null) } }
                )
            ) {
                setChatInFlight(false)
                return@launch
            }
            // 批十：打字路径同路——天气走真数据工具，不进模型。
            if (com.jarvis.app.data.WeatherTool.looksLikeWeather(q)) {
                val city = com.jarvis.app.data.WeatherTool.extractCity(q) ?: JarvisPrefs.getWeatherCity(this@MainActivity)
                releaseInFinally = false
                com.jarvis.app.data.WeatherTool.fetch(city, tomorrow = q.contains("明天")) { answer ->
                    runOnUiThread {
                        setChatInFlight(false)
                        val a = answer ?: "天气没查到，可能是网络不通，你再试一次"
                        addBubble(a, mine = false)
                        speakReplyIfEnabled(a)
                    }
                }
                return@launch
            }
            // 第一梯队批一：注入改按这句话做相关性检索，不再是「最近 15 条全量拼」。
            val mem = MemoryService.getInjectableMemories(this@MainActivity, q)
            // 附件（2026-11-14）：带文件提问——图片走视觉模型，文本把内容拼进问题里。
            // 只进云端问答：本地小模型上下文装不下文件，直接跳过；本地指令/天气上面已过。
            val attachImage = AttachStore.imageB64
            val attachText = AttachStore.text
            val attachName = AttachStore.name
            if (attachImage != null) {
                releaseInFinally = false
                AttachStore.clear()
                CustomClient.askVision(this@MainActivity, q, attachImage,
                    onResult = { reply ->
                        runOnUiThread {
                            setChatInFlight(false)
                            addBubble(reply, mine = false)
                            speakReplyIfEnabled(reply)
                        }
                        triggerMemoryExtraction(q, reply)
                    },
                    onError = { msg ->
                        runOnUiThread {
                            setChatInFlight(false)
                            addBubble("看图失败：$msg", mine = false)
                        }
                    })
                return@launch
            }
            if (attachText != null) {
                releaseInFinally = false
                AttachStore.clear()
                askChatCustom("附件《${attachName}》的内容如下：\n$attachText\n\n问题：$q", mem, localTried = false)
                return@launch
            }
            // 批十调配 + 第二梯队批六再调配：智能调配开时 ChatRouter 综合内容/网络/电量/
            // 隐私信号判定，不只是"问答云端、闲聊本地"（与语音同路）
            val localReady = JarvisPrefs.isLocalLlmEnabled(this@MainActivity) && LocalLlm.isReady(this@MainActivity)
            if (localReady && JarvisPrefs.isLocalLlmPrefer(this@MainActivity) && !com.jarvis.app.net.ChatRouter.cloudFirst(this@MainActivity, q)) {
                // 本地模型上下文预算小，只要精简版记忆（Top-2），不是云端那份 mem（Top-8）。
                val localMem = MemoryService.getInjectableMemories(this@MainActivity, q, topN = 2)
                val local = LocalLlm.generate(this@MainActivity, q, localMem)
                if (!local.isNullOrBlank()) {
                    setChatInFlight(false)
                    addBubble(local, mine = false)
                    speakReplyIfEnabled(local)
                    triggerMemoryExtraction(q, local)
                    return@launch
                }
                releaseInFinally = false
                askChatCustom(q, mem, localTried = true)
                return@launch
            }
            releaseInFinally = false
            askChatCustom(q, mem, localTried = false)
            } catch (e: Exception) {
                setChatInFlight(false)
                addBubble("出错了：${e.message}", mine = false)
            } finally {
                if (releaseInFinally) setChatInFlight(false)
            }
        }
        // S24：回调永不回的兜底——180 秒后仍在途就放行并提示（模型侧最长约 3 分钟超时）。
        // 只认自己那一代，免得误清之后新发的那条。
        main.postDelayed({
            if (chatInFlight && chatFlightSeq == mySeq) {
                setChatInFlight(false)
                toast("上一条一直没回，已重置，你再发一次")
            }
        }, 180_000)
        return true
    }

    /** 批十：界面问答的朗读出口——主界面「朗读」开关开着（未静音）才出声；语音路径由 Agent 自己播，不走这里，防双播。 */
    private fun speakReplyIfEnabled(text: String) {
        if (!JarvisPrefs.isMuted(this)) {
            // 同上：心情标记不朗读，Edge 之前会把 [calm] 当词读出来。
            com.jarvis.app.tts.TtsRouter.speak(this, SpeechMood.parse(text).text, onStart = {}, onDone = {})
        }
    }

    /**
     * 第一梯队批二：视觉链路自测——现画一张白底黑字写着一个随机数字的小图，发给
     * CustomClient.askVision 问"图里是什么数字"，回复里包含这个数字才算真正识图成功。
     * 只是"接口没报 HTTP 错误"不算数——模型完全可能忽略图片、只按文字瞎编一个答案，
     * 那种情况下旧的"接口通不通"判断法会误报"能用"。
     */
    private fun runVisionProbe(onDone: (Boolean, String) -> Unit) {
        val digit = (1..9).random()
        val bmp = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply {
            color = Color.BLACK
            textSize = 180f
            textAlign = Paint.Align.CENTER
            isAntiAlias = true
        }
        canvas.drawText(digit.toString(), 150f, 210f, paint)
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        CustomClient.askVision(
            this, "这张图片正中央写着一个阿拉伯数字，只回答这一个数字，不要任何其他文字。", b64,
            onResult = { reply ->
                val got = Regex("\\d").find(reply)?.value
                if (got == digit.toString()) {
                    onDone(true, "视觉链路正常：发了数字 $digit，模型答对了。")
                } else {
                    onDone(false, "视觉链路不可靠：发了数字 $digit，模型回答「${reply.take(40)}」——" +
                        "接口没报错，但没能正确识图，可能是模型不支持识图或在瞎猜。")
                }
            },
            onError = { msg -> onDone(false, "视觉链路不通：$msg") }
        )
    }

    /** 第一梯队批一：问答回复之后异步触发隐式记忆提取，不阻塞 UI，失败不影响对话。 */
    private fun triggerMemoryExtraction(userText: String, reply: String) {
        uiScope.launch { MemoryService.extractImplicit(this@MainActivity, userText, reply) }
    }

    private fun askChatCustom(text: String, mem: String, localTried: Boolean) {
        CustomClient.ask(this, text, memoryContext = mem,
            onResult = { reply ->
                runOnUiThread {
                    setChatInFlight(false)
                    addBubble(reply, mine = false)
                    speakReplyIfEnabled(reply)
                }
                triggerMemoryExtraction(text, reply)
            },
            onError = { e ->
                val canFallback = !localTried && JarvisPrefs.isLocalLlmEnabled(this) && LocalLlm.isReady(this)
                if (!canFallback) {
                    runOnUiThread {
                        setChatInFlight(false)
                        addBubble("出错了：$e（Key 在设置里填）", mine = false)
                    }
                    return@ask
                }
                // 云端失败 → 本地兜底（批五），答不出再报原来的错
                uiScope.launch {
                    val localMem = MemoryService.getInjectableMemories(this@MainActivity, text, topN = 2)
                    val local = LocalLlm.generate(this@MainActivity, text, localMem)
                    setChatInFlight(false)
                    if (!local.isNullOrBlank()) {
                        addBubble("（云端连不上，本地模型答）$local", mine = false)
                        speakReplyIfEnabled(local)
                        triggerMemoryExtraction(text, local)
                    } else {
                        addBubble("出错了：$e（Key 在设置里填）", mine = false)
                    }
                }
            })
    }

    // 按压缩放只在视觉层（0.97 倍，80ms），OnTouchListener 返回 false，不吞点击、不改长按行为。
    // （第 2 批的按压态背景 liquidGlassButtonBg 已随真玻璃第 3 批删掉：最后一处调用者是
    // 设置行，换真玻璃后无人再用；attachPressScale 仍在用——底部三个圆钮 + 目录行 +
    // 分段按钮都贴着它。）
    private fun attachPressScale(v: View) {
        v.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
            }
            false
        }
    }

    // 真液态玻璃第 2 批：底部三个圆钮的玻璃壳——把 ImageButton 包进 LiquidGlassView。
    // 参数与第 1 批气泡同一套（CLEAR 材质、白 8%、折射 80/斜面 32/色散 0.05），
    // 按钮比气泡还矮，adaptiveLensScale 会再钳一档；动态背景开、背景来源定死根布局。
    // 库自带的按压效果不要开：ImageButton 吃掉了触摸，玻璃自己的 onTouchEvent
    // 拿不到 ACTION_DOWN（库没有 onInterceptTouchEvent）；按压反馈仍走
    // attachPressScale（贴在图标上，0.97x/80ms，与旧版同一套），图标缩、玻璃不动。
    // 第 82 批（用户：底部状态栏的液态玻璃颜色太深，要浅一点）：CLEAR 材质自带
    // 固定压暗层，圆钮又坐在背景最暗的底部，整圈发黑。加白 20% 染色提亮——
    // 只提亮度，不改色相。
    // 第 85 批：参数放宽到 View——麦克风钮是普通 View，也要包玻璃壳。
    private fun glassWrapButton(btn: View, radiusDp: Float): LiquidGlassView {
        val r = dp(radiusDp.toInt()).toFloat()
        return LiquidGlassView(this).apply {
            setCornerRadii(r, r, r, r)
            material = GlassMaterial.CLEAR
            refractionHeight = 80f
            bevelWidth = 32f
            dispersionStrength = 0.05f
            enableSensorHighlight = true
            enablePressEffect = false
            enableDynamicBackground = true
            backdropSource = rootLayout
            glassTint = HudPalette.withAlpha(Color.WHITE, 0.20f)
            addView(btn, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
    }

    // 真液态玻璃第 3 批：设置行三类（目录行 / 开关行 / 分段按钮）的玻璃壳——把行内容
    // 包进 LiquidGlassView。参数与第 1、2 批同一套（CLEAR 材质、折射 80/
    // 斜面 32/色散 0.05），行比气泡还矮，adaptiveLensScale 会再钳一档；设置页会
    // 滚动，动态背景开、背景来源定死根布局。库自带的按压效果不要开（见第 2 批）。
    // 第 86 批（用户令：设置页玻璃不要压黑）：注释里写的“白 8%”代码里从来没有，
    // 设置行一直是裸 CLEAR、压暗层全吃。加白 20% 提亮（第 82 批底栏钮同款）。
    private fun glassWrapRow(v: View, radiusDp: Float): LiquidGlassView {
        val r = dp(radiusDp.toInt()).toFloat()
        return LiquidGlassView(this).apply {
            setCornerRadii(r, r, r, r)
            material = GlassMaterial.CLEAR
            refractionHeight = 80f
            bevelWidth = 32f
            dispersionStrength = 0.05f
            enableSensorHighlight = true
            enablePressEffect = false
            enableDynamicBackground = true
            backdropSource = rootLayout
            glassTint = HudPalette.withAlpha(Color.WHITE, 0.20f)
            addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    // ---------- 底部：静音 / 麦克风 / 键盘切换 + 折叠输入行 ----------

    private fun buildBottomPanel(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        // 方案 A·底色：改透明，透出 homePanel 的渐变（见 chatScroll）；输入行与麦克风行本身的样式不动。
        background = null
        // 底栏收窄：下边距 14dp→6dp，麦克风那一行整体往下贴到底边，省出来的空间给上面的舞台。
        setPadding(dp(16), dp(4), dp(16), dp(6))

        inputRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
            chatInput = EditText(this@MainActivity).apply {
                hint = "跟 Jarvis 说点什么…"
                setTextColor(Color.WHITE)
                setHintTextColor(0x61FFFFFF.toInt())
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                // H13/Andee TextInputActivity 同款：单行锁定，回车即发送、不换行。
                maxLines = 1
                inputType = android.text.InputType.TYPE_CLASS_TEXT
                // M52：回车键变发送键，按下即发送。
                imeOptions = EditorInfo.IME_ACTION_SEND
                setOnEditorActionListener { _, actionId, _ ->
                    if (actionId == EditorInfo.IME_ACTION_SEND) {
                        sendChat()
                        true
                    } else false
                }
            }
            addView(chatInput)
            // M34：发送按钮记下来，发送中与输入框一起置灰/禁用。
            sendButton = Button(this@MainActivity).apply {
                text = "发送"
                setOnClickListener { sendChat() }
            }
            addView(sendButton)
        }
        addView(inputRow)

        // 竖屏第 4 批：设置齿轮移到这里——麦克风行最右端（屏幕右下角），与顶栏齿轮同一个入口（toggleSettings）。
        // 第 85 批：三个主按钮不再用占满剩余宽度的居中容器——麦克风框居中、静音/手写相对它左右对称，
        // 齿轮固定在行尾；输入行在上面一行，发送按钮不在同一行，互不重叠；齿轮在底部面板里，不盖聊天记录。
        // 第 85 批（用户令：底部重排、麦克风缩小+加玻璃、设置仍在底栏）：
        // 麦克风以整行正中为锚，静音/手写左右对称，设置扳手仍在行尾。旧的
        // LinearLayout + 权重居中会让整组中心偏离屏中心（扳手占了行尾宽度），
        // 改 RelativeLayout：麦克风框 centerInParent，左右两钮相对它定位。
        val micRow = RelativeLayout(this@MainActivity).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        muteButton = ImageButton(this@MainActivity).apply {
            setImageResource(if (JarvisPrefs.isMuted(this@MainActivity)) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off)
            // 真液态玻璃第 2 批：44x40dp 药丸形（圆角取短边一半 20dp）；背景改透明，
            // 玻璃由外面的 LiquidGlassView 给（见 glassWrapButton）。
            background = null
            attachPressScale(this)
            contentDescription = "回答朗读开关"
            setOnClickListener {
                // L27：与 HudBridge.toggleVoice 共用同一把锁，翻转是原子的，文案不会跟状态打架。
                val next = synchronized(voiceToggleLock) {
                    val n = !JarvisPrefs.isMuted(this@MainActivity)
                    JarvisPrefs.setMuted(this@MainActivity, n)
                    n
                }
                setImageResource(if (next) android.R.drawable.ic_lock_silent_mode else android.R.drawable.ic_lock_silent_mode_off)
                toast(if (next) "回答朗读已关，只显示文字" else "回答朗读已开")
            }
        }
        // 竖屏第 1 批：按钮下的「朗读」标签已删（只留喇叭图标按钮本身）。
        val muteCol = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }
        muteCol.addView(glassWrapButton(muteButton, 20f), LinearLayout.LayoutParams(dp(44), dp(40)))
        // 第 85 批：muteCol 不在这里加——它的相对位置要参照 micFxWrap 的 id，
        // 在 micFxWrap 建好后（下面）再加进 micRow。

        // 麦克风动效：56dp 圆钮，外面套一个 84dp 的框（动效圈有地方伸展），
        // 脉冲环/旋转弧/均衡条都居中叠在框里，平时 GONE，只在对应状态才显示。
        // 第 85 批：框 96→84dp（麦克风 64→56dp，动效圈跟着缩）；框以整行正中为锚，
        // id 供左右两钮相对定位。
        micFxWrap = FrameLayout(this@MainActivity).apply {
            id = View.generateViewId()
            layoutParams = RelativeLayout.LayoutParams(dp(84), dp(84)).apply {
                addRule(RelativeLayout.CENTER_IN_PARENT)
            }
        }
        // 第 85 批：麦克风 64→56dp（比 44dp 的钮只大一点）；底色改半透明渐变，
        // 玻璃壳在外面给（下面包 glassWrapButton），透出背景的折射。
        micButton = View(this@MainActivity).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0x9900F0FF.toInt(), 0x997000FF.toInt())).apply {
                shape = GradientDrawable.OVAL
            }
            setOnClickListener {
                // L32：聆听/思考/播报态时麦克风钮改为打断（调 stopAll），不再硬重置重听。
                if (JarvisAgent.currentState() != "idle") {
                    JarvisAgent.stopAll(this@MainActivity)
                    toast("已打断")
                } else {
                    JarvisAgent.triggerListenFromAssist(this@MainActivity)
                }
            }
        }
        // 第 85 批：麦克风包进液态玻璃壳（跟静音/手写/设置同一套 CLEAR 材质、
        // 白 20% 染色、折射 80/斜面 32/色散 0.05），圆角 28dp = 圆形。
        val micGlass = glassWrapButton(micButton, 28f)
        micFxWrap.addView(micGlass, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        micPulseRing1 = View(this@MainActivity).apply {
            background = makeMicRingDrawable()
            visibility = View.GONE
        }
        micFxWrap.addView(micPulseRing1, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        micPulseRing2 = View(this@MainActivity).apply {
            background = makeMicRingDrawable()
            visibility = View.GONE
        }
        micFxWrap.addView(micPulseRing2, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER))
        micArcView = makeMicArcView().apply { visibility = View.GONE }
        micFxWrap.addView(micArcView, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER))
        micEqRow = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val bars = mutableListOf<View>()
        repeat(5) {
            val bar = View(this@MainActivity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(2).toFloat()
                    setColor(0xE6FFFFFF.toInt())
                }
            }
            micEqRow.addView(bar, LinearLayout.LayoutParams(dp(4), dp(20)).apply {
                marginStart = dp(2); marginEnd = dp(2)
            })
            bars.add(bar)
        }
        micEqBars = bars
        micFxWrap.addView(micEqRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        micRow.addView(micFxWrap)
        // 第 85 批：静音在麦克风左边，隔 24dp。
        micRow.addView(muteCol, RelativeLayout.LayoutParams(dp(44), dp(40)).apply {
            addRule(RelativeLayout.LEFT_OF, micFxWrap.id)
            addRule(RelativeLayout.CENTER_VERTICAL)
            marginEnd = dp(24)
        })
        // 动效的 Animator 只建一次，状态切换时只 start/cancel。
        // 脉冲环（聆听）：一个 ValueAnimator 驱动两圈涟漪，第二圈错开半个周期。
        micPulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1400
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                setPulseRing(micPulseRing1, t)
                setPulseRing(micPulseRing2, (t + 0.5f) % 1f)
            }
        }
        // 旋转弧（思考）：整圈 360° 匀速转。
        micArcAnimator = ObjectAnimator.ofFloat(micArcView, "rotation", 0f, 360f).apply {
            duration = 1200
            repeatCount = ObjectAnimator.INFINITE
            interpolator = LinearInterpolator()
        }
        // 均衡条（回复）：每根条独立的 scaleY 往返动画，时长与起延错开。
        micEqBars.forEachIndexed { i, bar ->
            ObjectAnimator.ofFloat(bar, "scaleY", 0.35f, 1f).apply {
                duration = 320L + i * 60L
                startDelay = (i * 90).toLong()
                repeatCount = ObjectAnimator.INFINITE
                repeatMode = ObjectAnimator.REVERSE
                interpolator = LinearInterpolator()
                micEqAnimators.add(this)
            }
        }

        keyboardToggle = ImageButton(this@MainActivity).apply {
            setImageResource(android.R.drawable.ic_menu_edit)
            // 真液态玻璃第 2 批：44x44dp 药丸形（圆角 22dp）；背景改透明，玻璃由外面的壳给。
            background = null
            attachPressScale(this)
            setOnClickListener {
                if (showInput) hideInputRow() else showInputRow()
            }
        }
        // 第 85 批：手写在麦克风右边，与静音对称，隔 24dp。
        micRow.addView(glassWrapButton(keyboardToggle, 22f), RelativeLayout.LayoutParams(dp(44), dp(44)).apply {
            addRule(RelativeLayout.RIGHT_OF, micFxWrap.id)
            addRule(RelativeLayout.CENTER_VERTICAL)
            marginStart = dp(24)
        })

        settingsGearButton = ImageButton(this@MainActivity).apply {
            setImageResource(android.R.drawable.ic_menu_manage)
            // 真液态玻璃第 2 批：48x48dp 药丸形（圆角 24dp，等于圆形）；背景改透明，玻璃由外面的壳给；
            // 图标/内边距/尺寸一律不动。
            background = null
            attachPressScale(this)
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { toggleSettings() }
            contentDescription = "设置"
        }
        settingsGearWrap = glassWrapButton(settingsGearButton, 24f)
        // 第 85 批：设置扳手仍在底栏行尾（用户令：不要放右上角），贴父布局右端。
        micRow.addView(settingsGearWrap, RelativeLayout.LayoutParams(dp(48), dp(48)).apply {
            addRule(RelativeLayout.ALIGN_PARENT_END)
            addRule(RelativeLayout.CENTER_VERTICAL)
        })
        addView(micRow)

        // 竖屏第 1 批：下面的「点击麦克风开始语音交互」提示字已删。
        detailView = TextView(this@MainActivity).apply {
            textSize = 11f
            setTextColor(0x61FFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        addView(detailView)
        // 显示方式一批：工具调用轨迹行——大脑调工具时这里显示“正在查备忘…”、
        // 查完显示结果首行；最终回复一到就清掉。不进对话记录、不朗读、不占气泡。
        traceView = TextView(this@MainActivity).apply {
            textSize = 11f
            setTextColor(0x61FFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        addView(traceView)
    }

    /** M52：输入行展开/收起的唯一入口，展开时显示键盘、收起时隐藏键盘（返回键也走这里）。 */
    private fun showInputRow() {
        showInput = true
        inputRow.visibility = View.VISIBLE
        chatInput.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(chatInput, InputMethodManager.SHOW_IMPLICIT)
        // H13/Andee TextInputActivity 同款：没有焦点的窗口发出的 IME 请求会被悄悄丢掉，
        // 250ms 后再补一次。
        chatInput.postDelayed({
            if (showInput && !isFinishing) {
                imm?.showSoftInput(chatInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }, IME_RETRY_MS)
    }

    private fun hideInputRow() {
        showInput = false
        inputRow.visibility = View.GONE
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(chatInput.windowToken, 0)
        chatInput.clearFocus()
    }

    // ---------- 设置/自检二级页：内容跟之前交付的一样，没有改动 ----------

    private fun toggleSettings() {
        showingSettings = !showingSettings
        settingsScroll.visibility = if (showingSettings) View.VISIBLE else View.GONE
        // 第 100 批：设置页照片层只在设置页打开时显示——开关设置页时重算一次，
        // 打开时透出设置页自己的图，关掉时立刻藏起，不让它盖住主界面。
        refreshSettingsBackground()
        if (showingSettings) {
            // 设置页是根布局上的覆盖层，横竖屏都能打开；打开时两套主界面内容都藏起来，WebView 也停渲染。
            contentView.visibility = View.GONE
            hudWebView.visibility = View.GONE
            hudWebView.onPause()
            stopHudPeriodicRefresh()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            closeSettingsPage()
            refresh()
            refreshMemoryList()
            refreshSkillList()
            refreshLocalStatus()
        } else {
            applyOrientationLayout()
            // L13：关设置后对话滑到底（Andee onSizeChanged 同款兜底）。
            if (::chatScroll.isInitialized) chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
            // M37：补推设置页开着时暂存的字幕。
            flushPendingSubtitles()
            // M41：设置页打开期间的状态变化没写过去重标记，关掉就无条件重推一次，不丢同步。
            hudLastPushedState = null
            pushHudState(JarvisAgent.currentState())
            // M49/L28：关设置后把暂缓的拉起队列与 assist/晨报/提醒 intent 补执行。
            maybeLaunchPendingApp()
            runDeferredAssist()
        }
    }

    private fun buildSettingsPanel(): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "设置"; textSize = 22f; setTextColor(Color.WHITE)
            setPadding(0, dp(4), 0, dp(12))
        })
        root.addView(TextView(this).apply {
            text = "‹ 回到对话"; textSize = 15f; setTextColor(HudPalette.GALAXY_MID)
            setPadding(0, dp(4), 0, dp(12))
            setOnClickListener { toggleSettings() }
        })

        // 真机反馈（jk-v11）：设置改二级页面——先进目录，点一类进一类，不再十个分区一长条。
        settingsListPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settingsPageHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        settingsPageContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settingsPageHost.addView(TextView(this).apply {
            text = "‹ 返回设置目录"; textSize = 15f; setTextColor(HudPalette.GALAXY_MID)
            setPadding(0, dp(4), 0, dp(12))
            setOnClickListener { closeSettingsPage() }
        })
        settingsPageHost.addView(settingsPageContent)
        root.addView(settingsListPanel)
        root.addView(settingsPageHost)

        val pages = listOf<Triple<String, String, (LinearLayout) -> Unit>>(
            Triple("✅", "功能自检", { v -> buildSelfCheckSection(v) }),
            Triple("💬", "对话与语音", { v -> buildVoiceSettingsSection(v) }),
            Triple("🖼️", "主界面", { v -> buildHomeScreenSection(v) }),
            Triple("🎨", "设置页背景", { v -> buildSettingsBgSection(v) }),
            Triple("👁️", "视觉看屏", { v -> buildVisionSection(v) }),
            Triple("🚀", "常驻与入口", { v -> buildEntrySection(v) }),
            Triple("🔗", "Shizuku 配对", { v -> buildShizukuSection(v) }),
            Triple("🧠", "记忆", { v -> buildMemorySection(v) }),
            Triple("🧩", "技能", { v -> buildSkillSection(v) }),
            Triple("🤖", "本地模型", { v -> buildLocalLlmSection(v) }),
            Triple("📢", "主动播报", { v -> buildAnnounceSection(v) }),
            Triple("⏰", "晨报与出发提醒", { v -> buildBriefSection(v) }),
            Triple("🗓️", "定时任务", { v -> buildScheduledTaskSection(v) }),
            Triple("📋", "操作审计", { v -> buildAuditSection(v) }),
            Triple("🛡️", "工具审批", { v -> buildToolApprovalSection(v) }),
            Triple("🎙️", "语音纪要", { v -> buildVoiceNoteSection(v) }),
            Triple("ℹ️", "关于", { v -> buildAboutSection(v) })
        )
        for ((icon, title, builder) in pages) {
            val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            builder(page)
            styleSettingsInputs(page)
            settingsPages[title] = page
            settingsListPanel.addView(settingRow(icon, title) { openSettingsPage(title) })
        }
        return ScrollView(this).apply { addView(root) }
    }

    private fun openSettingsPage(title: String) {
        val page = settingsPages[title] ?: return
        (page.parent as? android.view.ViewGroup)?.removeView(page)
        settingsPageContent.removeAllViews()
        settingsPageContent.addView(page)
        settingsListPanel.visibility = View.GONE
        settingsPageHost.visibility = View.VISIBLE
        settingsScroll.scrollTo(0, 0)
        if (title == "主界面") {
            refreshPortraitBgStatus()
            refreshStageModeStatus()
            refreshDialogueBgStatus()
        }
        if (title == "设置页背景") {
            refreshSettingsBgStatus()
            refreshSettingsBgCustomRows()
        }
        if (title == "Shizuku 配对") refreshShizukuStatus()
        if (title == "工具审批") refreshToolApprovalRows()
        if (title == "语音纪要") refreshVoiceNoteRows()
        if (title == "定时任务") refreshScheduledTaskRows()
    }

    private fun closeSettingsPage() {
        if (!::settingsPageHost.isInitialized) return
        settingsPageHost.visibility = View.GONE
        settingsListPanel.visibility = View.VISIBLE
        settingsScroll.scrollTo(0, 0)
    }

    /** 第 111 批：工具审批设置页（FoneClaw 审批模型）。33 个工具按风险分组，
     * 点一行切换档位（自动放行 → 每次确认 → 拒绝），立即存；“全部恢复默认”
     * 按风险把每档清回默认。页是启动时建一次的，行状态由 refreshToolApprovalRows()
     * 在打开页时（与每次点按后）重算，与 Shizuku 页同款。 */
    private fun buildToolApprovalSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "工具审批"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        root.addView(TextView(this).apply {
            text = "点一行切换档位：自动放行 → 每次确认 → 拒绝，立即生效。默认按风险定：只读不敏感的自动放行，其余先问你；拒绝的工具大脑不会再调。"; textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        })
        toolApprovalSummaryView = TextView(this).apply {
            textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        }
        root.addView(toolApprovalSummaryView)
        var currentRisk: ToolApproval.Risk? = null
        for (entry in ToolApproval.entries()) {
            if (entry.risk != currentRisk) {
                currentRisk = entry.risk
                root.addView(sectionTitle("「${ToolApproval.riskLabel(entry.risk)}」"))
            }
            val modeView = TextView(this).apply {
                textSize = 14f; setTextColor(HudPalette.ICE)
                setPadding(dp(8), 0, 0, 0)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = null
                attachPressScale(this)
            }
            row.addView(TextView(this).apply {
                text = entry.displayName; textSize = 16f; setTextColor(HudPalette.ICE)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(modeView)
            row.setOnClickListener {
                val next = when (ToolApproval.mode(this, entry.method)) {
                    ToolApproval.Mode.AUTO -> ToolApproval.Mode.ASK
                    ToolApproval.Mode.ASK -> ToolApproval.Mode.DENY
                    ToolApproval.Mode.DENY -> ToolApproval.Mode.AUTO
                }
                ToolApproval.setMode(this, entry.method, next)
                refreshToolApprovalRows()
            }
            toolApprovalModeViews[entry.method] = modeView
            root.addView(glassWrapRow(row, 14f).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            })
        }
        root.addView(btn("全部恢复默认") {
            ToolApproval.resetAll(this)
            refreshToolApprovalRows()
            toast("工具审批已恢复默认")
        })
        refreshToolApprovalRows()
    }

    /** 重算审批页每一行的档位文字与顶部的计数。页未建好时（启动中）直接返回。 */
    private fun refreshToolApprovalRows() {
        if (!::toolApprovalSummaryView.isInitialized) return
        var auto = 0; var ask = 0; var deny = 0
        for ((method, view) in toolApprovalModeViews) {
            val m = ToolApproval.mode(this, method)
            view.text = ToolApproval.modeLabel(m)
            when (m) {
                ToolApproval.Mode.AUTO -> auto++
                ToolApproval.Mode.ASK -> ask++
                ToolApproval.Mode.DENY -> deny++
            }
        }
        toolApprovalSummaryView.text = "自动放行 $auto 个 · 每次确认 $ask 个 · 拒绝 $deny 个"
    }

    /** 第 119 批：定时任务设置页（FoneClaw Automations 侧栏页）。
     * 点一行开关启用/停用，✕ 删除；新建与手动跑走 scheduled_task_* 工具。
     * 页是启动时建一次的，行由 refreshScheduledTaskRows() 在打开页时
     * （与每次点按后）重建，与工具审批页同款。 */
    private fun buildScheduledTaskSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "定时任务"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        root.addView(TextView(this).apply {
            text = "到点自动跑：只读本地数据 + 只读网上查资料 + 模型摘要，结果发通知；不点屏幕、不发消息。Android 可能晚几分钟，关机错过的不补跑。点一行开关，✕ 删除。"; textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        })
        scheduledTaskRowsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(scheduledTaskRowsContainer)
        refreshScheduledTaskRows()
    }

    /** 重建定时任务页的每一行。页未建好时（启动中）直接返回。 */
    private fun refreshScheduledTaskRows() {
        if (!::scheduledTaskRowsContainer.isInitialized) return
        scheduledTaskRowsContainer.removeAllViews()
        val tasks = ScheduledTaskScheduler.listTasks(this)
        if (tasks.isEmpty()) {
            scheduledTaskRowsContainer.addView(TextView(this).apply {
                text = "还没有定时任务：跟 Jarvis 说“每天 7:30 给我一份早报”就能建。"; textSize = 14f; setTextColor(HudPalette.ICE); setPadding(0, dp(16), 0, 0)
            })
            return
        }
        for (task in tasks) {
            val stateView = TextView(this).apply {
                text = if (task.enabled) "已启用" else "已停用"; textSize = 14f; setTextColor(HudPalette.ICE)
                setPadding(dp(8), 0, dp(8), 0)
            }
            val delView = TextView(this).apply {
                text = "✕"; textSize = 16f; setTextColor(0xFFFF8888.toInt()); setPadding(dp(8), 0, 0, 0)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = null
                attachPressScale(this)
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(TextView(this).apply {
                text = task.title; textSize = 16f; setTextColor(HudPalette.ICE)
            })
            val time = "%02d:%02d".format(task.hour, task.minute)
            val next = when {
                !task.enabled -> "没有下次（已停用）"
                task.nextRunAt > 0 -> "下次 " + ScheduledTaskScheduler.fmtTime(task.nextRunAt)
                else -> "没有下次"
            }
            texts.addView(TextView(this).apply {
                text = "$time · " + ScheduledTaskScheduler.repeatLabel(task.repeat, task.daysOfWeek) +
                    " · " + ScheduledTaskScheduler.execLabel(task.executionType) + " · $next"
                textSize = 12f; setTextColor(0xB3FFFFFF.toInt())
            })
            row.addView(texts)
            row.addView(stateView)
            row.addView(delView)
            row.setOnClickListener {
                val fresh = ScheduledTaskScheduler.loadTask(this, task.id) ?: run {
                    refreshScheduledTaskRows()
                    return@setOnClickListener
                }
                val updated = fresh.copy(
                    enabled = !fresh.enabled,
                    revision = fresh.revision + 1,
                    updatedAt = System.currentTimeMillis(),
                )
                ScheduledTaskScheduler.saveTask(this, updated)
                if (updated.enabled) {
                    ScheduledTaskScheduler.schedule(this, updated)
                    toast("「${task.title}」已启用")
                } else {
                    ScheduledTaskScheduler.cancel(this, fresh)
                    toast("「${task.title}」已停用，未来触发已取消")
                }
                refreshScheduledTaskRows()
            }
            delView.setOnClickListener {
                val fresh = ScheduledTaskScheduler.loadTask(this, task.id)
                if (fresh != null) ScheduledTaskScheduler.cancel(this, fresh)
                ScheduledTaskScheduler.deleteTaskFile(this, task.id)
                toast("已删除「${task.title}」")
                refreshScheduledTaskRows()
            }
            scheduledTaskRowsContainer.addView(glassWrapRow(row, 14f).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            })
        }
    }

    /** 第 112 批：语音纪要页（FoneClaw 语音纪要插件 + memo_* 工具的录音入口）。
     * 录音 → 离线转写 → 模型出摘要+章节 → 存成备忘。页是启动时建一次的，
     * 状态由 refreshVoiceNoteRows() 在打开页时（与每次处理完后）重算；
     * 录音中每 500ms 推一次计时/电平，停录后才跑转写（转写与摘要都在后台线程）。
     * 录音状态存在 VoiceNoteRecorder 单例里，页关了再开也不丢；退出设置页
     * 不停录——录音是独立的，想停回来点停止就行。 */
    private fun buildVoiceNoteSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "语音纪要"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        root.addView(TextView(this).apply {
            text = "点开始录音，对着手机说话；点停止后自动转写、让模型整理出摘要和章节、存成一条备忘。录音是离线识别，不用联网；摘要走聊天模型。"; textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        })
        voiceNoteStatusView = TextView(this).apply {
            text = "没在录音"; textSize = 14f; setTextColor(HudPalette.ICE); setPadding(0, dp(12), 0, 0)
        }
        root.addView(voiceNoteStatusView)
        val recordButton = btn(if (VoiceNoteRecorder.isRecording()) "停止并整理" else "开始录音") {
            onVoiceNoteRecordClick()
        }
        voiceNoteRecordButton = recordButton
        root.addView(recordButton)
        voiceNoteResultView = TextView(this).apply {
            textSize = 14f; setTextColor(HudPalette.ICE); setPadding(0, dp(12), 0, 0)
        }
        root.addView(voiceNoteResultView)
        root.addView(sectionTitle("最近的备忘"))
        voiceNoteMemoList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(voiceNoteMemoList)
        refreshVoiceNoteRows()
    }

    /** 语音纪要页的录音按钮：开始/停止切换。停止后在后台跑转写+摘要+存备忘，
     * 结果回来进对话（addBubble + 朗读，与晨报/提醒通知同款）。 */
    private fun onVoiceNoteRecordClick() {
        if (VoiceNoteRecorder.isRecording()) {
            voiceNoteRecordButton?.isEnabled = false
            voiceNoteStatusView.text = "正在停录…"
            main.removeCallbacks(voiceNoteTimerRunnable)
            val file = VoiceNoteRecorder.stop()
            voiceNoteRecordButton?.text = "开始录音"
            if (file == null) {
                voiceNoteStatusView.text = "没录到声音"
                voiceNoteRecordButton?.isEnabled = true
                return
            }
            voiceNoteStatusView.text = "正在转写…"
            VoiceNoteProcessor.process(this, file) { result ->
                runOnUiThread {
                    voiceNoteStatusView.text = "已整理完"
                    voiceNoteResultView.text = result
                    addBubble(result, mine = false)
                    if (!JarvisPrefs.isMuted(this)) {
                        com.jarvis.app.tts.TtsRouter.speak(this, result, onStart = {}, onDone = {})
                    }
                    voiceNoteRecordButton?.isEnabled = true
                    refreshVoiceNoteRows()
                }
            }
            return
        }
        // 开始录音：先看录音权限，没给就申请（6205），给了再点一次开始。
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 6205)
            toast("先给录音权限，给了再点一次开始录音")
            return
        }
        // 电平回调在录音线程，只记数；界面刷新由计时 Runnable 每 500ms 推。
        val err = VoiceNoteRecorder.start(this) { _: Float -> }
        if (err != null) {
            voiceNoteStatusView.text = "录音没开始：$err"
            return
        }
        voiceNoteRecordButton?.text = "停止并整理"
        voiceNoteStatusView.text = "录音中 00:00 · 电平 0%"
        main.post(voiceNoteTimerRunnable)
    }

    /** 重算语音纪要页：录音状态行、最近 10 条备忘（点一行看全文）。页未建好时直接返回。 */
    private fun refreshVoiceNoteRows() {
        if (!::voiceNoteStatusView.isInitialized) return
        if (!VoiceNoteRecorder.isRecording()) {
            voiceNoteStatusView.text = "没在录音"
            voiceNoteRecordButton?.text = "开始录音"
        }
        uiScope.launch(Dispatchers.IO) {
            val memos = MemoCommands.recentMemos(this@MainActivity, 10)
            withContext(Dispatchers.Main) {
                if (!::voiceNoteMemoList.isInitialized) return@withContext
                voiceNoteMemoList.removeAllViews()
                if (memos.isEmpty()) {
                    voiceNoteMemoList.addView(TextView(this@MainActivity).apply {
                        text = "还没有备忘，录一段就有"; textSize = 14f; setTextColor(0xB3FFFFFF.toInt())
                    })
                    return@withContext
                }
                for (m in memos) {
                    val row = TextView(this@MainActivity).apply {
                        text = "「${m.title}」— ${m.content.replace("\n", " ").take(30)}（${if (m.status == "done") "已完成" else "进行中"}）"
                        textSize = 14f; setTextColor(HudPalette.ICE)
                        setPadding(dp(8), dp(10), dp(8), dp(10))
                    }
                    row.setOnClickListener {
                        voiceNoteResultView.text = "「${m.title}」\n${m.content}"
                    }
                    voiceNoteMemoList.addView(row)
                }
            }
        }
    }

    private fun fmtVoiceNoteElapsed(ms: Long): String {
        val s = (ms / 1000).toInt()
        return "%02d:%02d".format(s / 60, s % 60)
    }

    /** 关于页（2026-10-24 用户定）：上一张 Jarvis 金属字图标放大展示。 */
    private fun buildAboutSection(root: LinearLayout) {
        root.addView(ImageView(this).apply {
            setImageResource(R.drawable.about_jarvis)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        })
        val ver = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        root.addView(TextView(this).apply {
            text = if (ver.isEmpty()) "Jarvis · 个人智能助手" else "Jarvis · 个人智能助手（$ver）"
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        })
    }

    /** 功能自检页（原设置页顶部块，拆成二级页）：状态、无障碍/电池/常驻入口、悬浮球开关、节点读取。 */
    private fun buildSelfCheckSection(root: LinearLayout) {
        statusView = TextView(this).apply { textSize = 15f; setTextColor(Color.WHITE); setPadding(0, dp(12), 0, 0) }
        val orbRow = switchRow("悬浮球", "由无障碍服务承载，关闭后悬浮球消失", OrbController.isEnabled(), onChecked = { checked ->
            if (orbSwitchUpdating) return@switchRow
            if (!JarvisAccessibilityService.isRunning()) {
                toast("先开启无障碍服务，悬浮球由它承载")
                orbSwitchUpdating = true
                orbSwitch?.isChecked = false
                orbSwitchUpdating = false
                return@switchRow
            }
            OrbController.setEnabled(checked)
            refresh()
        }, onCreated = { orbSwitch = it })
        // 第二梯队批八：悬浮球现在支持摆在屏幕任意位置（不再强制吸左右边）、贴边一段
        // 时间不碰会自动收起一部分、腾出手指误触的地方；这个开关只管"贴边自动收起"
        // 这一下，不想要可以关掉，关了之后贴边也会一直完整显示，不会收起。
        val orbAutoHideRow = switchRow("悬浮球贴边自动收起", "贴着屏幕左右边一段时间不碰，自动收起大半，留一小截在外面",
            JarvisPrefs.isOrbEdgeAutoHideEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setOrbEdgeAutoHideEnabled(this@MainActivity, checked)
        }
        val detail2 = TextView(this).apply { textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(12), 0, 0) }

        root.addView(statusView)
        root.addView(btn("开启无障碍服务（悬浮球靠它承载，无需单独的悬浮窗权限）") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(btn("申请电池优化豁免") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        })
        root.addView(btn("申请通讯录权限（「打电话给…」指令要用）") {
            requestPermissions(arrayOf(android.Manifest.permission.READ_CONTACTS), 6201)
        })
        // 第 110 批：短信工具（sms_list / send_sms）与新建联系人（contacts_create）
        // 的运行时权限，走同一套自检页申请入口。
        root.addView(btn("申请短信权限（读短信、发短信要用）") {
            requestPermissions(arrayOf(android.Manifest.permission.READ_SMS, android.Manifest.permission.SEND_SMS), 6202)
        })
        root.addView(btn("申请通话记录权限（查未接来电要用）") {
            requestPermissions(arrayOf(android.Manifest.permission.READ_CALL_LOG), 6203)
        })
        root.addView(btn("申请写通讯录权限（新建联系人要用）") {
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_CONTACTS), 6204)
        })
        // 第 113 批：日历工具（calendar_*）的运行时权限，读+写一次申请。
        root.addView(btn("申请日历权限（查日程、记日程要用）") {
            requestPermissions(
                arrayOf(android.Manifest.permission.READ_CALENDAR, android.Manifest.permission.WRITE_CALENDAR),
                6206,
            )
        })
        // 第 114 批：设备控制工具的运行时权限——蓝牙（扫附近设备、配对要用）、
        // 定位（扫 Wi-Fi、扫蓝牙要用）。
        root.addView(btn("申请蓝牙权限（扫附近蓝牙、配对要用）") {
            requestPermissions(
                arrayOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT),
                6207,
            )
        })
        root.addView(btn("申请定位权限（扫 Wi-Fi、扫蓝牙要用）") {
            requestPermissions(
                arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION),
                6208,
            )
        })
        // 第 115 批：相册权限（打开照片、截图要用；API 33+ 是
        // READ_MEDIA_IMAGES，32 及以下是 READ_EXTERNAL_STORAGE）。
        root.addView(btn("申请相册权限（打开照片、截图要用）") {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                requestPermissions(arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES), 6209)
            } else {
                requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), 6209)
            }
        })
        root.addView(btn("启动常驻服务") { startKeepAlive(manual = true) })
        root.addView(orbRow)
        root.addView(orbAutoHideRow)
        root.addView(btn("测试：读取当前界面") {
            if (!JarvisAccessibilityService.isRunning()) { toast("无障碍未开启，读不到界面"); return@btn }
            detail2.text = "界面节点树（前 600 字）：\n" + JarvisAccessibilityService.perceiveScreenTree().take(600)
        })
        root.addView(btn("刷新状态") { refresh() })
        root.addView(detail2)
    }

    /** 二期：模型开关、API Key、唤醒词开关与灵敏度、打断说话开关——都在设置里直接能看能改。 */
    private fun buildVoiceSettingsSection(root: LinearLayout) {
        val section = TextView(this).apply {
            text = "对话与语音设置"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        }
        root.addView(section)

        // 模型开关：GLM（默认，内置智谱）/ 自定义（下面三项自己填）/ DeepSeek（内置 deepseek-flash）
        // / 自动（简单任务 GLM，跨应用多步骤 DeepSeek，见 TaskRouter；聊天固定走 GLM）。
        // 聊天、任务、看屏都跟着走（自动档下任务按路由走、聊天仍走 GLM）。
        root.addView(segmentedRow("模型", listOf("GLM", "自定义", "DeepSeek", "自动"),
            when (JarvisPrefs.getModelMode(this)) { "custom" -> 1; "deepseek" -> 2; "auto" -> 3; else -> 0 }) { i ->
            val next = when (i) { 1 -> "custom"; 2 -> "deepseek"; 3 -> "auto"; else -> "glm" }
            JarvisPrefs.setModelMode(this, next)
            toast(
                when (next) {
                    "custom" -> "改用自定义模型"
                    "deepseek" -> "改用 DeepSeek（deepseek-flash）"
                    "auto" -> "自动选模型（简单任务 GLM，跨应用多步骤 DeepSeek）"
                    else -> "改用 GLM（内置智谱）"
                }
            )
        })

        root.addView(sectionTitle("API Key（GLM 与自定义共用）"))
        val customKeyInput = EditText(this).apply {
            hint = "Key（GLM 模式下填智谱 Key）"; setTextColor(Color.WHITE)
            setText(JarvisPrefs.getCustomKey(this@MainActivity))
        }
        root.addView(customKeyInput)
        root.addView(primaryBtn("保存 Key") {
            JarvisPrefs.setCustomKey(this, customKeyInput.text.toString())
            toast("已保存")
        })

        // DeepSeek 的 Key 单独一个栏位（不顶掉上面共用的 Key）；地址和模型是内置的，不用填。
        // 自动模式下路由到 DeepSeek 的任务也用这把 Key。
        root.addView(sectionTitle("DeepSeek Key（DeepSeek 与自动模式使用）"))
        val deepSeekKeyInput = EditText(this).apply {
            hint = "DeepSeek API Key（sk-…）"; setTextColor(Color.WHITE)
            setText(JarvisPrefs.getDeepSeekKey(this@MainActivity))
        }
        root.addView(deepSeekKeyInput)
        root.addView(primaryBtn("保存 DeepSeek Key") {
            JarvisPrefs.setDeepSeekKey(this, deepSeekKeyInput.text.toString())
            toast("已保存")
        })

        root.addView(sectionTitle("自定义模型（仅自定义模式使用）"))
        val customBaseInput = EditText(this).apply {
            hint = "接口地址（如 https://xxx/v1）"; setTextColor(Color.WHITE)
            setText(JarvisPrefs.getCustomBaseUrl(this@MainActivity))
        }
        val customModelInput = EditText(this).apply {
            hint = "模型名"; setTextColor(Color.WHITE)
            setText(JarvisPrefs.getCustomModel(this@MainActivity))
        }
        root.addView(customBaseInput)
        root.addView(customModelInput)
        root.addView(primaryBtn("保存自定义模型") {
            JarvisPrefs.setCustomBaseUrl(this, customBaseInput.text.toString())
            JarvisPrefs.setCustomModel(this, customModelInput.text.toString())
            toast("已保存")
        })

        // ---- 播报声音：下拉选择 + 试听（批二新增） ----
        root.addView(sectionTitle("播报声音"))
        val savedVoice = JarvisPrefs.getVoice(this).ifBlank { com.jarvis.app.tts.EdgeVoices.DEFAULT_ID }
        var selectedVoice = savedVoice
        val voiceSpinner = android.widget.Spinner(this).apply {
            // 浅色主题下原 adapter 的选中行是深字、落在深底上看不清；选中行改白字、下拉行改深字。
            adapter = object : android.widget.ArrayAdapter<String>(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                com.jarvis.app.tts.EdgeVoices.LIST.map { it.label }
            ) {
                override fun getView(pos: Int, v: View?, parent: android.view.ViewGroup): View {
                    val tv = super.getView(pos, v, parent) as TextView
                    // 第 99 批：设置页自定义背景透出来时选中行改黑字（下拉行仍是系统浅底，深字不动）。
                    // 这里跟设置页背景走，不跟水滴背景走。
                    tv.setTextColor(if (isSettingsCustomBgActive()) Color.BLACK else HudPalette.ICE)
                    return tv
                }
                override fun getDropDownView(pos: Int, v: View?, parent: android.view.ViewGroup): View {
                    val tv = super.getDropDownView(pos, v, parent) as TextView
                    tv.setTextColor(0xFF111111.toInt())
                    return tv
                }
            }
            val idx = com.jarvis.app.tts.EdgeVoices.LIST.indexOfFirst { it.id == savedVoice }.coerceAtLeast(0)
            setSelection(idx)
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    selectedVoice = com.jarvis.app.tts.EdgeVoices.LIST[pos].id
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        }
        root.addView(voiceSpinner)
        val previewBtn = styleBtn(Button(this), false).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        }
        previewBtn.text = "试听"
        previewBtn.setOnClickListener {
            if (com.jarvis.app.tts.EdgeTts.isSpeaking()) {
                com.jarvis.app.tts.EdgeTts.stop()
                previewBtn.text = "试听"
                return@setOnClickListener
            }
            previewBtn.text = "停止"
            val label = com.jarvis.app.tts.EdgeVoices.labelFor(selectedVoice)
            com.jarvis.app.tts.EdgeTts.speak(
                this, "您好，我是 Jarvis，这是$label，现在的声音就是这样。",
                voice = selectedVoice, ratePct = JarvisPrefs.getRatePct(this), pitchHz = JarvisPrefs.getPitchHz(this),
                onStart = {}, onDone = { ok ->
                    main.post {
                        previewBtn.text = "试听"
                        if (!ok) toast("试听失败：Edge 语音连不上（网络原因居多）")
                    }
                }
            )
        }
        root.addView(previewBtn)
        root.addView(primaryBtn("保存声音选择") {
            JarvisPrefs.setVoice(this, selectedVoice)
            toast("已保存，先点“试听”确认效果")
        })
        // 批八：语音引擎三档（治两个声来回跳）——自动/只用云扬/只用系统。
        root.addView(segmentedRow("语音引擎", listOf("自动", "只用云扬", "只用系统"),
            when (JarvisPrefs.getTtsEngine(this)) {
                "edge" -> 1
                "system" -> 2
                else -> 0
            }) { i ->
            val next = when (i) {
                1 -> "edge"
                2 -> "system"
                else -> "auto"
            }
            JarvisPrefs.setTtsEngine(this, next)
            toast(
                when (next) {
                    "edge" -> "只用云扬：断网时只出文字，不换系统声"
                    "system" -> "只用系统语音：不依赖网络"
                    else -> "自动：云扬失败重试一次，再落系统语音"
                }
            )
        })
        // 批十：天气默认城市（问天气不带城市名时用这个）
        root.addView(TextView(this).apply {
            text = "天气默认城市（问天气不带城市时用）"
            textSize = 12f
            setTextColor(0xB3FFFFFF.toInt())
            setPadding(0, dp(10), 0, 0)
        })
        val cityInput = EditText(this).apply {
            setText(JarvisPrefs.getWeatherCity(this@MainActivity))
            setTextColor(Color.WHITE)
            setHintTextColor(0x61FFFFFF.toInt())
        }
        root.addView(cityInput)
        root.addView(primaryBtn("保存天气城市") {
            JarvisPrefs.setWeatherCity(this, cityInput.text.toString().trim())
            toast("天气默认城市已保存：${JarvisPrefs.getWeatherCity(this)}")
        })

        root.addView(sectionTitle("唤醒词"))
        root.addView(switchRow("开启唤醒词「贾维斯」", "轻量 MFCC+DTW 本地检测，只认已录制的唤醒短语；未录制时开了也不起作用",
            JarvisPrefs.isWakeEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setWakeEnabled(this@MainActivity, checked)
            if (checked) WakeWordEngine.resume() else WakeWordEngine.pause()
        })

        // 旧唤醒严格度三档已随旧的离线识别轮询一并撤掉（新唤醒是 MFCC+DTW，阈值在录制的模板里）。
        root.addView(TextView(this).apply {
            text = "唤醒词模板与 Andee 同一格式（wake_templates.json）；已在 Andee 录过唤醒词的，把模板文件迁过来即可直接用，未录制需另行录制。"
            textSize = 11f; setTextColor(0x8AFFFFFF.toInt()); setPadding(0, dp(4), 0, dp(8))
        })

        root.addView(switchRow("播报时允许被打断说话", "默认关：麦克风点击才启用；开着时播报期间会开麦听打断",
            JarvisPrefs.isBargeInEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setBargeInEnabled(this@MainActivity, checked)
        })
    }

    /** 批二新增：视觉看屏配置——开关、模型/接口/Key 覆盖（留空复用自定义大模型）、看屏白名单。（坐标格式已按用户要求删除：网格标定法用不上。） */
    private fun buildVisionSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "视觉看屏（截图 + 多模态模型）"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        root.addView(switchRow("启用视觉看屏", "",
            JarvisPrefs.isVisionEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setVisionEnabled(this@MainActivity, checked)
        })
        root.addView(TextView(this).apply {
            text = "界面读不到文字、或点不到目标时，截图发给下面配置的模型兜底；银行/支付/钱包/系统设置类界面永不截图。"
            textSize = 11f; setTextColor(0x8AFFFFFF.toInt())
        })
        val vModel = EditText(this).apply { hint = "视觉模型（留空 = 同对话模型）"; setTextColor(Color.WHITE); setText(JarvisPrefs.getVisionModel(this@MainActivity)) }
        val vBase = EditText(this).apply { hint = "视觉接口地址（留空 = 同上）"; setTextColor(Color.WHITE); setText(JarvisPrefs.getVisionBaseUrl(this@MainActivity)) }
        val vKey = EditText(this).apply { hint = "视觉 Key（留空 = 同上）"; setTextColor(Color.WHITE); setText(JarvisPrefs.getVisionApiKey(this@MainActivity)) }
        root.addView(vModel); root.addView(vBase); root.addView(vKey)

        val whitelistInput = EditText(this).apply {
            hint = "额外允许看屏点击的 App 包名，每行一个"
            setTextColor(Color.WHITE)
            minLines = 2; maxLines = 4
            setText(JarvisPrefs.getVisionWhitelistRaw(this@MainActivity))
        }
        root.addView(TextView(this).apply { text = "看屏白名单（高级）"; textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0) })
        root.addView(whitelistInput)
        root.addView(TextView(this).apply {
            text = "坐标点击只在“不在黑名单 且 在看屏白名单内”的 App 里允许；含 bank/pay/wallet/settings 的包名会被原生层拒绝。"
            textSize = 11f; setTextColor(0x8AFFFFFF.toInt())
        })
        root.addView(primaryBtn("保存视觉看屏设置") {
            JarvisPrefs.setVisionModel(this, vModel.text.toString())
            JarvisPrefs.setVisionBaseUrl(this, vBase.text.toString())
            JarvisPrefs.setVisionApiKey(this, vKey.text.toString())
            JarvisPrefs.setVisionWhitelistRaw(this, whitelistInput.text.toString())
            JarvisAccessibilityService.setUserWhitelist(JarvisPrefs.visionWhitelistSet(this))
            toast("已保存")
        })
        // 第一梯队批二：视觉链路从未实测过"模型到底支不支持识图"——这条链路不行的话，
        // 看屏/跨应用截图兜底全都是摆设。按下按钮现画一张带数字的测试图发过去，
        // 模型答对数字才算真的通了，不是"接口没报错"就算数。
        val visionTestResult = TextView(this).apply {
            textSize = 12f; setTextColor(0x8AFFFFFF.toInt()); setPadding(0, dp(4), 0, 0)
        }
        root.addView(btn("测试视觉模型是否真的能识图") {
            visionTestResult.text = "测试中…（发一张图过去，等模型回答）"
            runVisionProbe { ok, detail ->
                runOnUiThread { visionTestResult.text = detail }
                AuditLog.append(this, "视觉链路自测", if (ok) "通过" else "未通过", detail)
            }
        })
        root.addView(visionTestResult)
        // 批十四补线：Andee 的 ScreenCapture（录屏截图兜底）授权入口——授权必须从 Activity 发起。
        // 无障碍截图拿不到图时任务循环才走这条；不授权不影响主链路（自动退回纯界面树）。
        root.addView(btn("录屏授权（跨应用截图兜底）") {
            val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
            if (mpm == null) {
                toast("这台手机拿不到录屏服务")
            } else {
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
            }
        })
    }

    /** 批二新增：常驻与入口——后台常驻待命开关、连续对话开关、几个系统设置快捷入口。 */
    private fun buildEntrySection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "常驻与入口"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        root.addView(switchRow("后台常驻待命", "前台服务 + 常驻通知，熄屏也能听“贾维斯”，耗电会增加",
            JarvisPrefs.isKeepAliveEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setKeepAliveEnabled(this@MainActivity, checked)
            if (checked) startKeepAlive(manual = true)
            // 关闭时不主动杀掉已经在跑的前台服务——只是不再"记住要常驻"，下次打开 App 不会自动再启动。
        })
        root.addView(switchRow("连续对话", "语音回答说完自动继续听，不用再喊一次唤醒词",
            JarvisPrefs.isContinuousChat(this@MainActivity)) { checked ->
            JarvisPrefs.setContinuousChat(this@MainActivity, checked)
        })
        val linkRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        linkRow.addView(btn("设为默认助手") {
            try {
                startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
            } catch (e: Exception) {
                toast("这台设备没有这个系统页面，去系统设置里手动找“默认数字助理”")
            }
        }.apply { layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) })
        root.addView(linkRow)
        root.addView(btn("授权读取通知（来电/短信播报要用）") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        root.addView(TextView(this).apply {
            text = "“默认助手”具体页面因 ROM 而异，找不到“贾维斯”选项就说明这台设备走的是另一条系统路径，" +
                "暂时只能靠悬浮球/磁贴唤起。"
            textSize = 11f; setTextColor(0x8AFFFFFF.toInt()); setPadding(0, dp(4), 0, 0)
        })
    }

    /** Shizuku 配对：状态行 + 配对按钮。状态分四档，未装/服务没起时不弹框，
     * 只改状态行提示；服务运行中、未授权时点按钮才弹授权框（已有监听器把结果
     * 记进审计）。进页时算一次，点按钮后重算一次；不轮询、不定时。 */
    private fun buildShizukuSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "Shizuku 配对"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        shizukuStatusText = TextView(this).apply {
            textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        }
        root.addView(shizukuStatusText)
        shizukuPairButton = btn("配对 Shizuku") {
            onShizukuPairClicked()
        }
        root.addView(shizukuPairButton)
        refreshShizukuStatus()
    }

    /** Shizuku 配对状态行 + 按钮：四档文案 + 已授权时按钮置灰、不再弹框。 */
    private fun refreshShizukuStatus() {
        if (!::shizukuStatusText.isInitialized) return
        val state = ShizukuHelper.pairingState(this)
        shizukuStatusText.text = when (state) {
            ShizukuHelper.PairingState.NOT_INSTALLED -> "Shizuku：没装 Shizuku 应用（先装上它）"
            ShizukuHelper.PairingState.NOT_RUNNING -> "Shizuku：已装，但服务没启动（先打开 Shizuku 应用，启动服务）"
            ShizukuHelper.PairingState.NOT_GRANTED -> "Shizuku：服务运行中，还没授权（点下面按钮配对）"
            ShizukuHelper.PairingState.GRANTED -> "Shizuku：已配对授权，小窗展开与关应用强停都能用"
        }
        if (::shizukuPairButton.isInitialized) {
            shizukuPairButton.isEnabled = state != ShizukuHelper.PairingState.GRANTED
            shizukuPairButton.text = if (state == ShizukuHelper.PairingState.GRANTED) "已配对" else "配对 Shizuku"
        }
    }

    /** 配对按钮按状态分流：未装/服务没起只提示、不弹框；未授权才弹授权框；已授权不再弹。 */
    private fun onShizukuPairClicked() {
        when (ShizukuHelper.pairingState(this)) {
            ShizukuHelper.PairingState.NOT_INSTALLED -> toast("没装 Shizuku 应用")
            ShizukuHelper.PairingState.NOT_RUNNING -> toast("先打开 Shizuku 应用，启动服务")
            ShizukuHelper.PairingState.NOT_GRANTED -> {
                if (!ShizukuHelper.requestPermission(this)) toast("授权框没弹起来")
            }
            ShizukuHelper.PairingState.GRANTED -> toast("Shizuku 已配对")
        }
        refreshShizukuStatus()
    }

    /** 彻底融合第 1 步：「主界面」分区——竖屏舞台背景图（图库自选，未选时用内置默认静帧）。 */
    private fun buildHomeScreenSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "主界面"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        // Orilo 主界面第 6 批（2026-11-16 用户要求）：主界面风格切换，显示名改成“贾维斯 / 动态水滴”
        // （内部还是经典 / Orilo 两个值）；切完重建 Activity 立即生效，两种效果都保留，
        // 随时能切回来（动态水滴里设置齿轮还在底部，随时能进设置）。
        root.addView(segmentedRow("主界面风格", listOf("贾维斯", "动态水滴"),
            if (JarvisPrefs.isOriloStyle(this)) 1 else 0) { i ->
            JarvisPrefs.setMainStyle(this, if (i == 1) JarvisPrefs.MAIN_STYLE_ORILO else JarvisPrefs.MAIN_STYLE_CLASSIC)
            toast(if (i == 1) "已切到动态水滴风格" else "已切回贾维斯风格")
            recreate()
        })
        // 第 90 批：动态水滴档下不藏起来了，改成“水滴背景”区；下面三组
        // （竖屏背景图 / 对话区背景图 / 竖屏舞台模式）只属于贾维斯档。
        // 第 102 批：对话图只在贾维斯档下；水滴档下水滴背景和对话框是一体
        // 的（要么动态动画、要么自定义图），不单独设对话图。
        if (JarvisPrefs.isOriloStyle(this)) {
            buildOriloBgSection(root)
            return
        }
        portraitBgStatusText = TextView(this).apply {
            textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        }
        refreshPortraitBgStatus()
        root.addView(portraitBgStatusText)
        root.addView(btn("从图库选一张竖屏背景图") {
            try {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_PICK_PORTRAIT_BG)
            } catch (e: Exception) {
                toast("打不开图库：${e.message}")
            }
        })
        root.addView(btn("恢复默认图") {
            JarvisPrefs.setPortraitBgUri(this, "")
            refreshStageImage()
            refreshPortraitBgStatus()
            refreshStageModeStatus()
            toast("已恢复默认图")
        })
        // 第 102 批：对话区背景图只在贾维斯档下（抽成单独函数，只这里调它）。
        buildDialogueBgSection(root)
        // 竖屏舞台动态/静态切换：当前模式 + 动画/静态图两项，点中即切换并立即生效。
        stageModeStatusText = TextView(this).apply {
            textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        }
        refreshStageModeStatus()
        root.addView(stageModeStatusText)
        root.addView(btn("竖屏舞台用动画") {
            setPortraitStageMode(false)
            toast("竖屏舞台已切到动画")
        })
        root.addView(btn("竖屏舞台用静态图") {
            setPortraitStageMode(true)
            toast("竖屏舞台已切到静态图")
        })
    }

    /** 第 101 批抽出来的对话区背景图（与舞台图分开选）——状态行 + 选图 + 清除（回深空渐变）。
     * 第 102 批：只在贾维斯档下用（全屏照片层 + homePanel 暗罩子）；水滴档下
     * 不设对话图（水滴背景和对话框是一体的）。只进对话区，不进设置页、不进水滴背景。 */
    private fun buildDialogueBgSection(root: LinearLayout) {
        dialogueBgStatusText = TextView(this).apply {
            textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        }
        refreshDialogueBgStatus()
        root.addView(dialogueBgStatusText)
        root.addView(btn("从图库选一张对话区背景图") {
            try {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_PICK_DIALOGUE_BG)
            } catch (e: Exception) {
                toast("打不开图库：${e.message}")
            }
        })
        root.addView(btn("清除对话区背景图") {
            JarvisPrefs.setDialogueBgUri(this, "")
            refreshDialogueBackground()
            refreshDialogueBgStatus()
            toast("对话区背景已恢复渐变")
        })
    }

    /** 第 90 批：动态水滴档下的“水滴背景”——默认动态 / 自定义静态图。 */
    private fun buildOriloBgSection(root: LinearLayout) {
        root.addView(segmentedRow("水滴背景", listOf("默认动态", "自定义"),
            if (JarvisPrefs.isOriloBgCustom(this)) 1 else 0) { i ->
            JarvisPrefs.setOriloBgMode(this, if (i == 1) JarvisPrefs.ORILO_BG_CUSTOM else JarvisPrefs.ORILO_BG_DEFAULT)
            refreshOriloBgStatus()
            refreshOriloBgCustomRows()
            refreshDialogueBackground() // 第 99 批：水滴背景只管主界面，不再动设置页背景（设置页只读自己的 key）。
            toast(if (i == 1) "已切到自定义背景" else "已切回默认动态")
        })
        oriloBgStatusText = TextView(this).apply {
            textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        }
        refreshOriloBgStatus()
        root.addView(oriloBgStatusText)
        oriloBgCustomRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        oriloBgCustomRows.addView(btn("从图库选一张背景图") {
            try {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_PICK_ORILO_BG)
            } catch (e: Exception) {
                toast("打不开图库：${e.message}")
            }
        })
        oriloBgCustomRows.addView(btn("恢复默认动态") {
            JarvisPrefs.setOriloBgMode(this, JarvisPrefs.ORILO_BG_DEFAULT)
            refreshOriloBgStatus()
            refreshOriloBgCustomRows()
            // 分段行的选中态由 segmentedRow 自己在点按时改；这里改完设置要重建页面才对上。
            recreate()
        })
        root.addView(oriloBgCustomRows)
        refreshOriloBgCustomRows()
    }

    private fun refreshOriloBgStatus() {
        if (!::oriloBgStatusText.isInitialized) return
        oriloBgStatusText.text = if (!JarvisPrefs.isOriloBgCustom(this)) {
            "水滴背景：默认动态（紫色流动背景）"
        } else if (JarvisPrefs.getOriloCustomBgUri(this).isBlank()) {
            "水滴背景：自定义（还没选图，先用默认动态顶着）"
        } else {
            "水滴背景：自定义（已选一张图，静态显示）"
        }
    }

    private fun refreshOriloBgCustomRows() {
        if (!::oriloBgCustomRows.isInitialized) return
        oriloBgCustomRows.visibility = if (JarvisPrefs.isOriloBgCustom(this)) android.view.View.VISIBLE else android.view.View.GONE
    }

    /** 第 99 批：设置页背景——单独列出来的入口，跟水滴背景彻底分开。
     * 默认 / 自定义两档，只读设置页自己的 key，不碰水滴背景的 key；
     * 主界面/动态水滴那边改背景，设置页这里不动，反过来也一样。 */
    private fun buildSettingsBgSection(root: LinearLayout) {
        root.addView(segmentedRow("设置页背景", listOf("默认", "自定义"),
            if (JarvisPrefs.isSettingsBgCustom(this)) 1 else 0) { i ->
            JarvisPrefs.setSettingsBgMode(this, if (i == 1) JarvisPrefs.SETTINGS_BG_CUSTOM else JarvisPrefs.SETTINGS_BG_DEFAULT)
            refreshSettingsBgStatus()
            refreshSettingsBgCustomRows()
            refreshDialogueBackground() // 第 99 批：切模式立刻重算设置页背景（自定义→透出自己的图，不压黑）。
            toast(if (i == 1) "已切到自定义背景" else "已切回默认背景")
        })
        settingsBgStatusText = TextView(this).apply {
            textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        }
        refreshSettingsBgStatus()
        root.addView(settingsBgStatusText)
        settingsBgCustomRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        settingsBgCustomRows.addView(btn("从图库选一张背景图") {
            try {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_PICK_SETTINGS_BG)
            } catch (e: Exception) {
                toast("打不开图库：${e.message}")
            }
        })
        settingsBgCustomRows.addView(btn("恢复默认背景") {
            JarvisPrefs.setSettingsBgMode(this, JarvisPrefs.SETTINGS_BG_DEFAULT)
            refreshSettingsBgStatus()
            refreshSettingsBgCustomRows()
            // 分段行的选中态由 segmentedRow 自己在点按时改；这里改完设置要重建页面才对上。
            recreate()
        })
        root.addView(settingsBgCustomRows)
        refreshSettingsBgCustomRows()
    }

    private fun refreshSettingsBgStatus() {
        if (!::settingsBgStatusText.isInitialized) return
        settingsBgStatusText.text = if (!JarvisPrefs.isSettingsBgCustom(this)) {
            "设置页背景：默认（深空渐变）"
        } else if (JarvisPrefs.getSettingsCustomBgUri(this).isBlank()) {
            "设置页背景：自定义（还没选图，先用默认顶着）"
        } else {
            "设置页背景：自定义（已选一张图，静态显示）"
        }
    }

    private fun refreshSettingsBgCustomRows() {
        if (!::settingsBgCustomRows.isInitialized) return
        settingsBgCustomRows.visibility = if (JarvisPrefs.isSettingsBgCustom(this)) android.view.View.VISIBLE else android.view.View.GONE
    }

    /** 批三新增：「记忆」分区——总开关、列表（分域+时间）、逐条删除、一键清空。数据在 MemoryService（Room）。 */
    private fun buildMemorySection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "记忆（画像与长期记忆）"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        root.addView(switchRow("启用长期记忆", "说“记住：……”写入，对话时自动带上",
            JarvisPrefs.isMemoryEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setMemoryEnabled(this@MainActivity, checked)
            refreshMemoryList()
        })
        // 第一梯队批一新增：自然语言隐式提取——不用说"记住"，聊天里提到的长期信息自动识别写入。
        // 每轮多打一次模型请求，不想要这个开销可以单独关掉（显式"记住："不受影响）。
        root.addView(switchRow("自动从聊天中学习", "不用说“记住”，Jarvis 自己判断要不要记（需额外一次模型请求）",
            JarvisPrefs.isMemoryAutoExtractEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setMemoryAutoExtractEnabled(this@MainActivity, checked)
        })
        memoryListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(memoryListContainer)
        root.addView(btn("刷新记忆列表") { refreshMemoryList() })
        root.addView(btn("清空全部记忆") {
            uiScope.launch {
                MemoryService.clearAll(this@MainActivity)
                toast("记忆已清空")
                refreshMemoryList()
            }
        })
        root.addView(btn("清空对话") {
            clearChat()
            toast("对话已清空")
        })
    }

    private fun refreshMemoryList() {
        if (!::memoryListContainer.isInitialized) return
        memoryListContainer.removeAllViews()
        if (!JarvisPrefs.isMemoryEnabled(this)) {
            memoryListContainer.addView(TextView(this).apply {
                text = "记忆已关闭，不会写入也不会带上。"; textSize = 12f; setTextColor(0x8AFFFFFF.toInt())
            })
            refreshSettingsTextColor() // 第 94 批：记忆开关切回来重填的行也按当前背景换字色。
            return
        }
        memoryListContainer.addView(TextView(this).apply {
            text = "加载中…"; textSize = 12f; setTextColor(0x8AFFFFFF.toInt())
        })
        uiScope.launch {
            val list = MemoryService.getAllMemories(this@MainActivity)
            memoryListContainer.removeAllViews()
            if (list.isEmpty()) {
                memoryListContainer.addView(TextView(this@MainActivity).apply {
                    text = "还没有记忆。对 Jarvis 说“记住：……”就能存一条。"; textSize = 12f; setTextColor(0x8AFFFFFF.toInt())
                })
                refreshSettingsTextColor() // 第 94 批：异步填进来的行也按当前背景换字色。
                return@launch
            }
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
            for (item in list) {
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                // 第一梯队批一：标出来源（手动/自动）与是否永久，方便用户辨认哪些是自己要求记的、
                // 哪些是 Jarvis 自己猜的、猜的那些什么时候会自动过期。
                val sourceTag = if (item.source == com.jarvis.app.memory.MemorySource.STATED.name) "手动" else "自动"
                val expiryTag = if (item.expiresAt == null) "永久" else "至 ${fmt.format(Date(item.expiresAt))}"
                row.addView(TextView(this@MainActivity).apply {
                    text = "[${item.domain}·$sourceTag·$expiryTag] ${item.content} · ${fmt.format(Date(item.timestamp))}"
                    textSize = 13f
                    setTextColor(0xFFE8ECF4.toInt())
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(styleBtn(Button(this@MainActivity).apply {
                    text = "删除"
                    setOnClickListener {
                        uiScope.launch {
                            MemoryService.deleteMemory(this@MainActivity, item.id)
                            refreshMemoryList()
                        }
                    }
                }, false))
                memoryListContainer.addView(row)
            }
            refreshSettingsTextColor() // 第 94 批：异步填进来的记忆行也按当前背景换字色。
        }
    }

    /** 批四新增：「技能」分区——总开关、技能列表（启停/计数/删除）、轨迹存技能、手动新建。数据在 SkillService（Room）。 */
    private fun buildSkillSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "技能（固化任务）"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        root.addView(switchRow("启用技能", "话里命中触发句就直接重播步骤",
            JarvisPrefs.isSkillEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setSkillEnabled(this@MainActivity, checked)
            refreshSkillList()
        })
        skillListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(skillListContainer)

        // 把最近点按轨迹存为技能
        val traceName = EditText(this).apply {
            hint = "给刚才的操作起个名（如：打开微信收款码）"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
        }
        root.addView(traceName)
        root.addView(primaryBtn("把最近操作存为技能") {
            val name = traceName.text.toString().trim()
            if (name.isEmpty()) {
                toast("先给技能起个名")
                return@primaryBtn
            }
            val trace = SkillTrace.snapshot()
            if (trace.isEmpty()) {
                toast("还没有可存的操作记录（先让 Jarvis 点按几次）")
                return@primaryBtn
            }
            uiScope.launch {
                SkillService.addSkill(this@MainActivity, name, name, SkillService.tapsToStepsJson(trace))
                SkillTrace.clear()
                traceName.text.clear()
                toast("技能「$name」已保存（${trace.size} 步）")
                refreshSkillList()
            }
        })

        // 手动新建技能：一行一步（开：包名 / 点：目标 / 等：毫秒 / 滑：下）
        val newName = EditText(this).apply {
            hint = "新技能名"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
        }
        val newTrigger = EditText(this).apply {
            hint = "触发句（话里包含它就执行，如：打开收款码）"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
        }
        val newSteps = EditText(this).apply {
            hint = "步骤，一行一步：开：包名 / 点：目标 / 输：要打的字 / 等：800 / 滑：下 / " +
                "场：${com.jarvis.app.command.DeviceCommands.sceneActionHints()}"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
            minLines = 3
        }
        root.addView(newName)
        root.addView(newTrigger)
        root.addView(newSteps)
        root.addView(primaryBtn("保存新技能") {
            val name = newName.text.toString().trim()
            val trigger = newTrigger.text.toString().trim()
            if (name.isEmpty() || trigger.isEmpty()) {
                toast("技能名和触发句都要填")
                return@primaryBtn
            }
            val arr = JSONArray()
            val lines = newSteps.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) {
                toast("至少写一步")
                return@primaryBtn
            }
            for ((i, line) in lines.withIndex()) {
                val obj: JSONObject? = when {
                    line.startsWith("开：") ->
                        JSONObject().put("t", "open").put("pkg", line.removePrefix("开：").trim())
                    line.startsWith("点：") ->
                        JSONObject().put("t", "tap").put("target", line.removePrefix("点：").trim())
                    // 第一梯队批三新增：输入步骤，紧跟在点开了输入框的"点：…"行之后才有意义，
                    // 这里不做这种上下文校验（校验起来太复杂），交给重播时如实报错。
                    line.startsWith("输：") ->
                        line.removePrefix("输：").trim().takeIf { it.isNotEmpty() }?.let {
                            JSONObject().put("t", "input").put("text", it)
                        }
                    // 第二梯队批六新增：场景动作步骤，action 用英文关键字，手写技能脚本时
                    // 提示里已经列出了可用值（见上面 hint 里的 sceneActionHints()）。
                    line.startsWith("场：") ->
                        line.removePrefix("场：").trim().takeIf { it.isNotEmpty() }?.let {
                            JSONObject().put("t", "sys").put("action", it)
                        }
                    line.startsWith("等：") ->
                        line.removePrefix("等：").trim().toLongOrNull()?.let {
                            JSONObject().put("t", "wait").put("ms", it)
                        }
                    line.startsWith("滑：") -> {
                        val d = line.removePrefix("滑：").trim()
                        if (d == "上" || d == "下") JSONObject().put("t", "swipe").put("dir", if (d == "上") "up" else "down") else null
                    }
                    else -> null
                }
                if (obj == null || obj.length() == 0 || (obj.optString("pkg").isEmpty() && obj.optString("t") == "open") ||
                    (obj.optString("target").isEmpty() && obj.optString("t") == "tap")
                ) {
                    toast("第 ${i + 1} 行看不懂：$line")
                    return@primaryBtn
                }
                arr.put(obj)
            }
            uiScope.launch {
                SkillService.addSkill(this@MainActivity, name, trigger, arr.toString())
                newName.text.clear(); newTrigger.text.clear(); newSteps.text.clear()
                toast("技能「$name」已保存")
                refreshSkillList()
            }
        })
        root.addView(btn("刷新技能列表") { refreshSkillList() })
    }

    private fun refreshSkillList() {
        if (!::skillListContainer.isInitialized) return
        skillListContainer.removeAllViews()
        if (!JarvisPrefs.isSkillEnabled(this)) {
            skillListContainer.addView(TextView(this).apply {
                text = "技能已关闭，不会命中也不会重播。"; textSize = 12f; setTextColor(0x8AFFFFFF.toInt())
            })
            refreshSettingsTextColor() // 第 94 批：技能开关切回来重填的行也按当前背景换字色。
            return
        }
        skillListContainer.addView(TextView(this).apply {
            text = "加载中…"; textSize = 12f; setTextColor(0x8AFFFFFF.toInt())
        })
        uiScope.launch {
            val list = SkillService.getAllSkills(this@MainActivity)
            skillListContainer.removeAllViews()
            if (list.isEmpty()) {
                skillListContainer.addView(TextView(this@MainActivity).apply {
                    text = "还没有技能。可以把最近操作存为技能，或在下面手动新建。"; textSize = 12f; setTextColor(0x8AFFFFFF.toInt())
                })
                refreshSettingsTextColor() // 第 94 批：异步填进来的行也按当前背景换字色。
                return@launch
            }
            for (item in list) {
                val stepCount = SkillService.parseSteps(item.stepsJson).size
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                row.addView(TextView(this@MainActivity).apply {
                    text = "${item.name}（${stepCount}步 · 触发：${item.triggerText} · 成功${item.successCount}/失败${item.failCount}）"
                    textSize = 13f
                    setTextColor(0xFFE8ECF4.toInt())
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(android.widget.Switch(this@MainActivity).apply {
                    isChecked = item.enabled
                    setOnCheckedChangeListener { _, checked ->
                        uiScope.launch {
                            SkillService.setEnabled(this@MainActivity, item, checked)
                        }
                    }
                })
                row.addView(styleBtn(Button(this@MainActivity).apply {
                    text = "删除"
                    setOnClickListener {
                        uiScope.launch {
                            SkillService.deleteSkill(this@MainActivity, item.id)
                            refreshSkillList()
                        }
                    }
                }, false))
                skillListContainer.addView(row)
            }
            refreshSettingsTextColor() // 第 94 批：异步填进来的技能行也按当前背景换字色。
        }
    }

    /** 批五新增：「本地模型」分区——导入 .task、开关、优先本地、maxTokens、试答、删除。运行时是 LocalLlm（MediaPipe）。 */
    private fun buildLocalLlmSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "本地模型（端侧小模型）"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        localStatusView = TextView(this).apply { textSize = 12f; setTextColor(0x8AFFFFFF.toInt()) }
        root.addView(localStatusView)
        refreshLocalStatus()
        root.addView(btn("导入模型文件（.task）") {
            try {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_PICK_MODEL)
            } catch (e: Exception) {
                toast("打不开文件选择器：${e.message}")
            }
        })
        root.addView(switchRow("启用本地模型", "",
            JarvisPrefs.isLocalLlmEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setLocalLlmEnabled(this@MainActivity, checked)
        })
        root.addView(switchRow("智能调配", "开 = 闲聊本地答、问答云端答；关 = 云端优先、本地只在云端失败时兜底",
            JarvisPrefs.isLocalLlmPrefer(this@MainActivity)) { checked ->
            JarvisPrefs.setLocalLlmPrefer(this@MainActivity, checked)
        })
        val tokensInput = EditText(this).apply {
            hint = "maxTokens（256–4096；gemma3n 上限 4096，旧 gemma3 上限 1024）"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(JarvisPrefs.getLocalMaxTokens(this@MainActivity).toString())
        }
        root.addView(tokensInput)
        root.addView(primaryBtn("保存 maxTokens") {
            val v = tokensInput.text.toString().trim().toIntOrNull()
            if (v == null) {
                toast("填个数字")
            } else {
                JarvisPrefs.setLocalMaxTokens(this@MainActivity, v)
                tokensInput.setText(JarvisPrefs.getLocalMaxTokens(this@MainActivity).toString())
                toast("已保存（实际生效值 ${JarvisPrefs.getLocalMaxTokens(this@MainActivity)}）")
            }
        })
        val testInput = EditText(this).apply {
            hint = "试答一句（如：给我讲个一句话笑话）"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
        }
        root.addView(testInput)
        root.addView(btn("用本地模型试答") {
            val q = testInput.text.toString().trim()
            if (q.isEmpty()) {
                toast("先写一句话")
                return@btn
            }
            if (!LocalLlm.isReady(this@MainActivity)) {
                toast("还没导入模型")
                return@btn
            }
            toast("本地生成中，稍等…")
            uiScope.launch {
                val out = LocalLlm.generate(this@MainActivity, q)
                toast(if (out.isNullOrBlank()) "本地模型没答出来（加载或生成失败）" else "本地答：${out.take(120)}")
            }
        })
        root.addView(btn("删除已导入的模型") {
            LocalLlm.deleteModel(this@MainActivity)
            refreshLocalStatus()
            toast("模型已删除")
        })
        // NPU 残留清理（2026-12-03 用户确认手机上还在，占 3.46GB 用户数据）：删 filesDir/npu/ 整目录。
        val npuStatusView = TextView(this).apply { textSize = 12f; setTextColor(0x8AFFFFFF.toInt()) }
        root.addView(npuStatusView)
        fun refreshNpuStatus() {
            val b = LocalLlm.npuResidualBytes(this@MainActivity)
            npuStatusView.text = if (b > 0) "NPU 残留模型：${"%.2f".format(b / 1024.0 / 1024.0 / 1024.0)} GB（NPU 档已删，文件还在）" else "无 NPU 残留文件"
        }
        refreshNpuStatus()
        root.addView(btn("清理 NPU 残留模型") {
            val freed = LocalLlm.deleteNpuResidual(this@MainActivity)
            refreshNpuStatus()
            toast(if (freed > 0) "已清理，腾出 ${"%.2f".format(freed / 1024.0 / 1024.0 / 1024.0)} GB" else "没有 NPU 残留文件")
        })
    }

    private fun refreshLocalStatus() {
        if (!::localStatusView.isInitialized) return
        localStatusView.text = LocalLlm.statusText(this)
    }

    @Deprecated("文件选择器回调")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK) {
                val ok = com.jarvis.app.screen.ScreenCapture.shared(this).start(resultCode, data)
                toast(if (ok) "录屏授权好了，截图兜底可用" else "录屏没启动起来：" + com.jarvis.app.screen.ScreenCapture.shared(this).lastError.ifEmpty { "再试一次" })
            } else {
                toast("没给录屏授权，截图兜底先不用")
            }
            return
        }
        // 第 90 批：动态水滴自定义背景——图库选图回调，拿持久授权存起来，立即换背景。
        if (requestCode == REQ_PICK_ORILO_BG) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) {
                    // 拿不到持久授权也先用着：本次能显示，下次打开可能回默认动态。
                }
                JarvisPrefs.setOriloCustomBgUri(this, uri.toString())
                refreshOriloBgStatus()
                refreshDialogueBackground() // 第 99 批：水滴背景只管主界面，不再动设置页背景。
                toast("水滴背景图已换")
            }
            return
        }
        // 第 99 批：设置页自定义背景——图库选图回调，拿持久授权存起来，立即换背景。
        // 只写设置页自己的 key，不碰水滴背景的 key。
        if (requestCode == REQ_PICK_SETTINGS_BG) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) {
                    // 拿不到持久授权也先用着：本次能显示，下次打开可能回默认。
                }
                JarvisPrefs.setSettingsCustomBgUri(this, uri.toString())
                refreshSettingsBgStatus()
                refreshDialogueBackground() // 第 99 批：选图后设置页立刻透出自己的图，不压黑。
                toast("设置页背景图已换")
            }
            return
        }
        // 彻底融合第 1 步：竖屏舞台背景图——图库选图回调，拿持久授权存起来，立即换图。
        if (requestCode == REQ_PICK_PORTRAIT_BG) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) {
                    // 拿不到持久授权也先用着：本次能显示，下次打开可能回默认图。
                }
                JarvisPrefs.setPortraitBgUri(this, uri.toString())
                refreshPortraitBgStatus()
                // 选了图就自动切到静态图，让用户马上看到效果（设置页关掉就看到变化）。
                setPortraitStageMode(true)
                refreshStageImage()
                toast("竖屏背景图已换")
            }
            return
        }
        // D 批·对话区背景图——图库选图回调，拿持久授权存起来，立即换背景。
        if (requestCode == REQ_PICK_DIALOGUE_BG) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (e: Exception) {
                    // 拿不到持久授权也先用着：本次能显示，下次打开可能回渐变。
                }
                JarvisPrefs.setDialogueBgUri(this, uri.toString())
                refreshDialogueBgStatus()
                refreshDialogueBackground()
                toast("对话区背景图已换")
            }
            return
        }
        // 附件（2026-11-14）：对话框选文件回调，读内容存起来，等下一句提问。
        if (requestCode == REQ_PICK_ATTACH_FILE) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                handleAttachUri(uri)
            }
            return
        }
        if (requestCode != REQ_PICK_MODEL) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        toast("模型导入中，文件大请稍等…")
        uiScope.launch {
            val path = LocalLlm.importPicked(this@MainActivity, uri)
            if (path != null) {
                JarvisPrefs.setLocalLlmPath(this@MainActivity, path)
                toast("模型已导入")
            } else {
                toast("导入失败，文件读不进来")
            }
            refreshLocalStatus()
        }
    }

    private fun parseHhMm(s: String): Int? {
        val p = s.trim().split(":")
        if (p.size != 2) return null
        val h = p[0].trim().toIntOrNull()
        val m = p[1].trim().toIntOrNull()
        if (h == null || m == null || h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    private fun fmtHhMm(min: Int): String = "%02d:%02d".format(min / 60, min % 60)

    /** 批六新增：「主动播报」分区——总开关、来电/短信开关、播报应用名单、勿扰时段。决策在 proactive/Announcer。 */
    private fun buildAnnounceSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "主动播报"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        root.addView(switchRow("启用主动播报", "来电/短信/指定应用通知读出来",
            JarvisPrefs.isAnnounceEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setAnnounceEnabled(this@MainActivity, checked)
        })
        root.addView(switchRow("播报来电", "",
            JarvisPrefs.isAnnounceCalls(this@MainActivity)) { checked ->
            JarvisPrefs.setAnnounceCalls(this@MainActivity, checked)
        })
        root.addView(switchRow("播报短信", "",
            JarvisPrefs.isAnnounceSms(this@MainActivity)) { checked ->
            JarvisPrefs.setAnnounceSms(this@MainActivity, checked)
        })
        root.addView(TextView(this).apply {
            text = "其他应用通知只播下面名单里的（一行一个包名，如 com.tencent.mm）；验证码类永远不读。"
            textSize = 12f; setTextColor(0x8AFFFFFF.toInt()); setPadding(0, dp(8), 0, 0)
        })
        val appsInput = EditText(this).apply {
            hint = "播报应用包名，一行一个"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
            minLines = 2
            setText(JarvisPrefs.getAnnounceAppsRaw(this@MainActivity))
        }
        root.addView(appsInput)
        root.addView(primaryBtn("保存播报应用名单") {
            JarvisPrefs.setAnnounceAppsRaw(this@MainActivity, appsInput.text.toString())
            toast("已保存")
        })
        root.addView(switchRow("勿扰时段不播", "",
            JarvisPrefs.isDndEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setDndEnabled(this@MainActivity, checked)
        })
        val dndStart = EditText(this).apply {
            hint = "勿扰开始（如 22:00）"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
            setText(fmtHhMm(JarvisPrefs.getDndStartMin(this@MainActivity)))
        }
        val dndEnd = EditText(this).apply {
            hint = "勿扰结束（如 08:00）"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
            setText(fmtHhMm(JarvisPrefs.getDndEndMin(this@MainActivity)))
        }
        root.addView(dndStart)
        root.addView(dndEnd)
        root.addView(primaryBtn("保存勿扰时段") {
            val s = parseHhMm(dndStart.text.toString())
            val e = parseHhMm(dndEnd.text.toString())
            if (s == null || e == null) {
                toast("时间格式不对，写成 22:00 这样")
            } else {
                JarvisPrefs.setDndStartMin(this@MainActivity, s)
                JarvisPrefs.setDndEndMin(this@MainActivity, e)
                toast("已保存")
            }
        })
    }

    /** 批六新增：「晨报与出发提醒」分区——晨报开关/时间（调度在 ReminderScheduler）、试听、出发提醒（固定提前量降级版）。 */
    private fun buildBriefSection(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "晨报与出发提醒"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        })
        val briefStatus = TextView(this).apply { textSize = 12f; setTextColor(0x8AFFFFFF.toInt()) }
        fun updateBriefStatus() {
            briefStatus.text = if (ReminderScheduler.isBriefOn(this)) {
                "晨报：每天 %02d:%02d".format(ReminderScheduler.briefHour(this), ReminderScheduler.briefMinute(this))
            } else {
                "晨报：关"
            }
        }
        root.addView(briefStatus)
        updateBriefStatus()
        val briefTime = EditText(this).apply {
            hint = "晨报时间（如 07:30）"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
            setText("%02d:%02d".format(ReminderScheduler.briefHour(this@MainActivity), ReminderScheduler.briefMinute(this@MainActivity)))
        }
        root.addView(briefTime)
        root.addView(primaryBtn("开启/更新晨报") {
            val t = parseHhMm(briefTime.text.toString())
            if (t == null) {
                toast("时间格式不对，写成 07:30 这样")
            } else if (ReminderScheduler.scheduleDailyBrief(this@MainActivity, t / 60, t % 60)) {
                updateBriefStatus()
                toast("晨报已开启")
            } else {
                toast("晨报没排上（闹钟权限？）")
            }
        })
        root.addView(btn("关闭晨报") {
            ReminderScheduler.cancelDailyBrief(this@MainActivity)
            updateBriefStatus()
            toast("晨报已关闭")
        })
        root.addView(btn("现在试听一份晨报") {
            toast("正在组稿（含天气查询，稍等）…")
            uiScope.launch {
                val text = com.jarvis.app.proactive.BriefComposer.compose(this@MainActivity)
                if (JarvisPrefs.isMuted(this@MainActivity)) {
                    toast(text.take(120))
                } else {
                    com.jarvis.app.tts.TtsRouter.speak(this@MainActivity, text, onStart = {}, onDone = {})
                }
            }
        })
        root.addView(TextView(this).apply {
            // 第二梯队批六：晨报的天气就是用这个城市——不在这里重复加一个输入框，
            // 复用"聊天"分区里已有的"天气默认城市"那一份设置，两处编辑同一个值容易让人
            // 以为是两份独立配置。
            text = "晨报播的天气城市，跟「天气默认城市」是同一个设置（在上面聊天分区里改）"
            textSize = 12f; setTextColor(0x8AFFFFFF.toInt()); setPadding(0, dp(4), 0, dp(8))
        })
        root.addView(switchRow("出发提醒", "带地点的日程，按固定提前量提醒；没有路程估算",
            JarvisPrefs.isDepartureEnabled(this@MainActivity)) { checked ->
            JarvisPrefs.setDepartureEnabled(this@MainActivity, checked)
        })
        val leadInput = EditText(this).apply {
            hint = "提前分钟数（如 30）"
            setTextColor(Color.WHITE); setHintTextColor(0x66FFFFFF); textSize = 14f
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(JarvisPrefs.getDepartureLeadMin(this@MainActivity).toString())
        }
        root.addView(leadInput)
        root.addView(primaryBtn("保存提前量") {
            val v = leadInput.text.toString().trim().toIntOrNull()
            if (v == null) {
                toast("填个数字")
            } else {
                JarvisPrefs.setDepartureLeadMin(this@MainActivity, v)
                toast("已保存")
            }
        })
        root.addView(btn("立即扫描今日日程排出发提醒 + 冲突提醒") {
            val n = com.jarvis.app.proactive.DeparturePlanner.scan(this@MainActivity)
            // 第二梯队批四：日程冲突提醒复用同一个"出发提醒"总开关和同一次扫描动作，
            // 不单独加开关——冲突检测本来就是"带地点的日程"之外对日程本身的另一种关心。
            val c = com.jarvis.app.proactive.DeparturePlanner.scanConflicts(this@MainActivity)
            toast(
                when {
                    !JarvisPrefs.isDepartureEnabled(this@MainActivity) -> "出发提醒没开"
                    n == 0 && c == 0 -> "没派出新的（没有带地点且来得及的日程/没有撞车的日程，或日历没授权）"
                    else -> "出发提醒 $n 条，冲突提醒 $c 条"
                }
            )
        })
    }

    /** 第 2 条「操作审计日志」：默认收起，不占屏幕——点开才看，符合"每屏只做一件事"的精简原则。 */
    private fun buildAuditSection(root: LinearLayout) {
        val section = TextView(this).apply {
            text = "操作审计日志"; textSize = 18f; setTextColor(Color.WHITE); setPadding(0, dp(24), 0, dp(8))
        }
        root.addView(section)
        val logView = TextView(this).apply {
            textSize = 11f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, 0); visibility = View.GONE
        }
        root.addView(btn("显示/隐藏日志") {
            if (logView.visibility == View.VISIBLE) {
                logView.visibility = View.GONE
            } else {
                val lines = AuditLog.readRecent(this)
                logView.text = if (lines.isEmpty()) "暂无记录" else lines.joinToString("\n\n")
                logView.visibility = View.VISIBLE
            }
        })
        root.addView(btn("清空日志") {
            AuditLog.clear(this); logView.text = "暂无记录"; toast("已清空")
        })
        // 导出日志（2026-11-14，用户：导出到手机文档）：先存一份带时间戳的副本到
        // 系统“文档”目录（MediaStore，Android 10+，不用额外权限）；文件名须与
        // AuditLog.FILE_NAME 一致（"jarvis_audit.log"）的是源文件。存不进去时
        // 回落到原来的系统分享。
        root.addView(btn("导出日志") {
            val logFile = File(filesDir, "jarvis_audit.log")
            if (!logFile.exists()) {
                toast("暂无日志可导出")
                return@btn
            }
            val share = {
                val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", logFile)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "Jarvis 操作审计日志")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, "导出日志"))
            }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.getDefault()).format(java.util.Date())
            val name = "jarvis_audit_$stamp.log"
            try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOCUMENTS)
                    }
                    val uri = contentResolver.insert(android.provider.MediaStore.Files.getContentUri("external"), values)
                        ?: throw IllegalStateException("MediaStore insert 返回空")
                    contentResolver.openOutputStream(uri)?.use { out -> logFile.inputStream().copyTo(out) }
                        ?: throw IllegalStateException("打不开文档输出流")
                    toast("已保存到 文档/$name")
                } else {
                    share()
                }
            } catch (e: Exception) {
                // 存文档失败时回落到系统分享，别让一次导出直接死掉。
                try { share() } catch (_: Exception) { toast("导出失败：${e.javaClass.simpleName}") }
            }
        })
        root.addView(logView)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // L24：先把新 intent 存下来，后面 getIntent() 才能拿到最新的 action/extra。
        setIntent(intent)
        handleAssistIntent(intent)
    }

    /** M49：拿到窗口焦点时再试一次待开队列（没焦点时拉起会被系统拦，之前直接丢了）。 */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            maybeLaunchPendingApp()
            runDeferredAssist()
        }
    }

    override fun onResume() {
        super.onResume()
        // 第 36 批：GL 渲染线程必须跟 Activity 生命周期走，否则切后台渲染线程不停。
        oriloDroplet?.onResume()
        // 可见性规则 6c：分屏/小窗时 Jarvis 不独占前台，另一半是其他 App 的页面，球要出现；
        // 全屏时才算自家前台、藏球。
        OrbController.setAppForeground(!isInMultiWindowMode)
        isResumed = true
        // jk-v66 小窗修复诊断：只在有待拉起队列时记一次（onResume 进来时），
        // 真机验证中转是否落全屏；无队列的日常 onResume 不刷屏。
        // 第 3 批：先清过期请求，诊断里不出现已死的队列。
        pruneExpiredLaunchQueue()
        if (pendingLaunchQueue.isNotEmpty()) {
            val diagW = window.decorView.width
            val diagH = window.decorView.height
            AuditLog.append(this, "本地指令", "前台拉起", "中转窗口诊断 onResume：小窗=${isInMultiWindowMode}，窗口=${diagW}x${diagH}，焦点=${hasWindowFocus()}")
        }
        maybeLaunchPendingApp()
        if (showingSettings) refresh()
        // 竖屏第 1 批：HUD WebView 竖屏也在舞台里渲染（上 2/3），回前台时恢复渲染并再推一次状态与面板；设置页开着时保持暂停。
        if (!showingSettings && ::hudWebView.isInitialized) {
            // M43：竖屏静态模式下 WebView 是特意暂停省电的，回前台也不恢复；其他情况才 onResume()。
            val portraitStatic = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                && JarvisPrefs.isPortraitUseStatic(this)
            if (!portraitStatic) hudWebView.onResume()
            hudLastPushedState = null
            pushHudState(JarvisAgent.currentState())
            hudWebView.evaluateJavascript("try{if(window.__jarvisRefreshModel)__jarvisRefreshModel()}catch(e){}", null)
            // 第 3 步：回横屏时面板真数据再推一次。
            pushHudPanels()
            // M44：原生面板开着回来，电量/日程/天气全是旧的，刷新一次（天气走 TTL，不会每次都发请求）。
            if (hudPanelOpen) {
                renderNativePanel()
                fetchHudWeather()
            }
            // M45：横屏前台才启动低频刷新。
            if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                scheduleHudPeriodicRefresh()
            }
        }
    }

    /** M45：横屏前台每 8 秒只推系统状态与 Agent 调度（天气/日程不跟这个频率），切走/关设置即停。 */
    private fun runHudPeriodicRefresh() {
        hudPeriodicRunning = false
        if (!isResumed || showingSettings) return
        if (resources.configuration.orientation != Configuration.ORIENTATION_LANDSCAPE) return
        if (::hudWebView.isInitialized && hudPageLoaded) {
            pushHudSys()
            pushHudAgents()
        }
        scheduleHudPeriodicRefresh()
    }

    private fun scheduleHudPeriodicRefresh() {
        if (hudPeriodicRunning) return
        hudPeriodicRunning = true
        main.postDelayed(hudPeriodicRunnable, 8000)
    }

    private fun stopHudPeriodicRefresh() {
        hudPeriodicRunning = false
        main.removeCallbacks(hudPeriodicRunnable)
    }

    /** 可见性规则 6c：前台分屏/小窗状态变化时重算球的门控（不重建 Activity 也会回调这里）。 */
    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean) {
        super.onMultiWindowModeChanged(isInMultiWindowMode)
        if (isResumed) OrbController.setAppForeground(!isInMultiWindowMode)
    }

    override fun onPause() {
        // 第 36 批：GL 渲染线程必须跟 Activity 生命周期走，否则切后台渲染线程不停
        // （费电，某些机型切回前台会崩或黑屏）。Claude 第 36 批审查指出。
        oriloDroplet?.onPause()
        isResumed = false
        stopHudPeriodicRefresh()
        if (::hudWebView.isInitialized) {
            hudWebView.onPause()
        }
        // 可见性规则 6a：置 false 时 OrbController 内有 600ms 防抖——权限弹窗、
        // 通知栏下拉这类短暂 onPause 不会让球闪现，真切走才放球。
        OrbController.setAppForeground(false)
        super.onPause()
    }

    override fun onDestroy() {
        stopMicFx()
        cancelOriloTyping() // 打字机停掉，别让它在 Activity 销毁后还发消息。
        stopHudPeriodicRefresh()
        if (::hudWebView.isInitialized) {
            // WebView 必须从父布局摘掉再 destroy，否则下次打开可能白屏。
            (hudWebView.parent as? android.view.ViewGroup)?.removeView(hudWebView)
            hudWebView.destroy()
        }
        // L23/S27：四处回调统一无条件置 null（原来 onStateChanged 还写 if != null 才清，留竞态口子）。
        JarvisAgent.onStateChanged = null
        JarvisAgent.onUserText = null
        JarvisAgent.onPartialText = null
        JarvisAgent.onReplyText = null
        JarvisAgent.onRunHudJs = null
        JarvisAgent.onProgressText = null
        JarvisAgent.onApprovalRequest = null
        // 显示方式一批：有确认卡在等点按时放掉——大脑不等满超时，直接按取消走。
        pendingApproval?.takeIf { !it.isResolved }?.resolve(ApprovalRequest.Outcome.CANCELLED)
        pendingApproval = null
        uiScope.cancel()
        super.onDestroy()
    }

    private fun handleAssistIntent(intent: Intent?) {
        JarvisAgent.start(this) // 幂等：App 自己打开时也顺带确保 eventSink 接上（不依赖常驻服务一定先启动）
        // jk-v66 前台拉起：任务循环把要开的包名交过来；已在前台就直接开，否则等 onResume 再开。
        if (intent?.getStringExtra(EXTRA_ACTION) == "launch_app") {
            val pkg = intent.getStringExtra(EXTRA_LAUNCH_PKG).orEmpty()
            if (pkg.isNotBlank()) {
                // M49：多个待开包进队列，不再用单个字段互相覆盖。
                // 第 3 批：入队记时间戳，10 秒过期丢弃，防幽灵拉起。
                if (pendingLaunchQueue.none { it.first == pkg }) {
                    pendingLaunchQueue.addLast(pkg to android.os.SystemClock.uptimeMillis())
                }
                maybeLaunchPendingApp()
            }
        }
        val action = intent?.getStringExtra(EXTRA_ACTION)
        // L28：设置页开着时 assist/晨报/提醒先暂存，等关设置回到对话再执行，不直接打断设置页。
        if (showingSettings && (action == "assist" || action == "morning_brief" || action == "reminder")) {
            deferredAssistIntent = intent
            return
        }
        if (action == "assist") {
            if (::detailView.isInitialized) detailView.text = "已通过悬浮球/磁贴/数字助理唤起，已开始听。"
            JarvisAgent.triggerListenFromAssist(this)
        }
        // 差距 9：悬浮球双击 = 切换打字输入（OrbController.onTextInputToggle 经 EXTRA_ACTION 进来）。
        if (action == "show_input") {
            if (showInput) hideInputRow() else showInputRow()
        }
        // 第 112 批：语音纪要——LocalCommands 的「录一段纪要」/「语音纪要」指令
        // 经 EXTRA_ACTION 进来，直接进设置页的语音纪要页（页已建好，打开即刷新）。
        if (action == "voice_note") {
            openSettingsPage("语音纪要")
        }
        // 批六：点开晨报/提醒/出发提醒的通知 → 正文进对话并朗读（静音时只显示）
        if (action == "morning_brief" || action == "reminder") {
            val body = intent.getStringExtra(EXTRA_TEXT).orEmpty()
            if (body.isNotBlank() && ::chatList.isInitialized) {
                addBubble(body, mine = false)
                if (!JarvisPrefs.isMuted(this)) {
                    com.jarvis.app.tts.TtsRouter.speak(this, body, onStart = {}, onDone = {})
                }
            }
        }
    }

    /** L28：设置页关掉/拿到焦点后，把暂存的那条 assist/晨报/提醒 intent 补执行一次。 */
    private fun runDeferredAssist() {
        val pending = deferredAssistIntent ?: return
        deferredAssistIntent = null
        handleAssistIntent(pending)
    }

    /** 第 3 批·丢弃过期拉起请求：队首超过 10 秒未执行就丢掉，下次 MainActivity
     * 拿焦点时不再把它拉起来（幽灵拉起的断法）。每丢一条写一条审计。 */
    private fun pruneExpiredLaunchQueue() {
        val now = android.os.SystemClock.uptimeMillis()
        while (true) {
            val head = pendingLaunchQueue.firstOrNull() ?: return
            if (now - head.second <= LAUNCH_QUEUE_TTL_MS) return
            pendingLaunchQueue.removeFirst()
            AuditLog.append(this, "本地指令", "前台拉起", "丢弃过期拉起请求：${head.first}（已等 ${(now - head.second) / 1000} 秒）")
        }
    }

    /** jk-v66 前台拉起：MainActivity 已在前台时，代开待开的包（前台身份拉起，Flyme 给全屏）。
     * S1/M49：启动成功返回后才出队；没 launchIntent 或抛异常时不静默丢——记审计、给可见提示，
     * 失败的保留在队首（下次 onResume/拿焦点再试）；没窗口焦点或设置页开着时暂缓，不硬拉。 */
    private fun maybeLaunchPendingApp() {
        // 第 3 批：先清过期请求，队首过期就丢弃，不再幽灵拉起。
        pruneExpiredLaunchQueue()
        if (!isResumed) return
        if (!hasWindowFocus()) return
        if (showingSettings) return
        val (pkg, _) = pendingLaunchQueue.firstOrNull() ?: return
        val launch = try {
            packageManager.getLaunchIntentForPackage(pkg)
        } catch (e: Exception) {
            null
        }
        if (launch == null) {
            pendingLaunchQueue.removeFirst()
            AuditLog.append(this, "本地指令", "前台拉起", "$pkg 没有能打开的界面，已丢弃")
            toast("打不开 $pkg：没有能打开的界面")
            maybeLaunchPendingApp()
            return
        }
        try {
            launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            // jk-v66 小窗修复诊断：实际拉起目标前记一次窗口状态，真机验证中转是否落全屏。
            val diagW = window.decorView.width
            val diagH = window.decorView.height
            AuditLog.append(this, "本地指令", "前台拉起", "中转窗口诊断拉起前：小窗=${isInMultiWindowMode}，窗口=${diagW}x${diagH}，焦点=${hasWindowFocus()}")
            startActivity(launch)
            pendingLaunchQueue.removeFirst()
            AuditLog.append(this, "本地指令", "前台拉起", "$pkg 已以前台身份拉起")
        } catch (e: Exception) {
            AuditLog.append(this, "本地指令", "前台拉起", "$pkg 拉起失败：${e.javaClass.simpleName}，已保留待重试")
            toast("打开 $pkg 失败：${e.javaClass.simpleName}")
        }
    }

    private fun startKeepAlive(manual: Boolean) {
        if (JarvisForegroundService.running) {
            if (manual) toast("常驻服务已在运行")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (manual) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7)
                toast("先授予录音权限，常驻服务才能启动")
            }
            return
        }
        try {
            ContextCompat.startForegroundService(this, Intent(this, JarvisForegroundService::class.java))
        } catch (e: Exception) {
            if (manual) toast("常驻服务启动失败：${e.message}")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startKeepAlive(manual = true)
        }
        if (requestCode == 6201) {
            toast(
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) "通讯录权限已给，「打电话给…」能用了"
                else "没给通讯录权限，「打电话给…」用不了"
            )
        }
        // 第 110 批：新申请的三个权限码，回报与 6201 同款。6202 一次申请
        // 两个权限（读短信 + 发短信），按位回报，不能只看第一个就说全给了。
        if (requestCode == 6202) {
            val readOk = grantResults.getOrNull(0) == PackageManager.PERMISSION_GRANTED
            val sendOk = grantResults.getOrNull(1) == PackageManager.PERMISSION_GRANTED
            toast(
                when {
                    readOk && sendOk -> "短信权限已给，读短信、发短信能用了"
                    readOk -> "读短信权限已给，发短信权限没给，发短信用不了"
                    sendOk -> "发短信权限已给，读短信权限没给，读短信用不了"
                    else -> "没给短信权限，读短信、发短信用不了"
                }
            )
        }
        if (requestCode == 6203) {
            toast(
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) "通话记录权限已给，查未接来电能用了"
                else "没给通话记录权限，查未接来电用不了"
            )
        }
        if (requestCode == 6204) {
            toast(
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) "写通讯录权限已给，新建联系人能用了"
                else "没给写通讯录权限，新建联系人用不了"
            )
        }
        // 第 112 批：6205——语音纪要录音（RECORD_AUDIO）。只报结果，不自动开始
        // 录音——权限回来时页可能已经不在前台，用户再点一次开始就是。
        if (requestCode == 6205) {
            toast(
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) "录音权限已给，再点一次开始录音"
                else "没给录音权限，语音纪要录不了"
            )
        }
        // 第 113 批：6206——日历（READ_CALENDAR + WRITE_CALENDAR）。按位回报，
        // 与 6202 同款：只给读能查不能记，只给写能记不能查。
        if (requestCode == 6206) {
            val readOk = grantResults.getOrNull(0) == PackageManager.PERMISSION_GRANTED
            val writeOk = grantResults.getOrNull(1) == PackageManager.PERMISSION_GRANTED
            toast(
                when {
                    readOk && writeOk -> "日历权限已给，查日程、记日程能用了"
                    readOk -> "读日历权限已给，查日程能用，记日程、改日程用不了"
                    writeOk -> "写日历权限已给，记日程能用，查日程用不了"
                    else -> "没给日历权限，查日程、记日程都用不了"
                }
            )
        }
        // 第 114 批：6207——蓝牙（BLUETOOTH_SCAN + BLUETOOTH_CONNECT），
        // 6208——定位（ACCESS_FINE_LOCATION + ACCESS_COARSE_LOCATION）。
        // 与 6202/6206 同款按位回报。
        if (requestCode == 6207) {
            val scanOk = grantResults.getOrNull(0) == PackageManager.PERMISSION_GRANTED
            val connOk = grantResults.getOrNull(1) == PackageManager.PERMISSION_GRANTED
            toast(
                when {
                    scanOk && connOk -> "蓝牙权限已给，扫附近蓝牙、配对能用了"
                    scanOk -> "蓝牙扫描权限已给，配对用的连接权限没给"
                    connOk -> "蓝牙连接权限已给，扫附近设备用的扫描权限没给"
                    else -> "没给蓝牙权限，扫附近蓝牙、配对用不了"
                }
            )
        }
        if (requestCode == 6208) {
            val fineOk = grantResults.getOrNull(0) == PackageManager.PERMISSION_GRANTED
            val coarseOk = grantResults.getOrNull(1) == PackageManager.PERMISSION_GRANTED
            toast(
                when {
                    fineOk || coarseOk -> "定位权限已给，扫 Wi-Fi、扫蓝牙能用了"
                    else -> "没给定位权限，扫 Wi-Fi、扫蓝牙用不了"
                }
            )
        }
        // 第 115 批：6209——相册（READ_MEDIA_IMAGES / READ_EXTERNAL_STORAGE）。
        if (requestCode == 6209) {
            val ok = grantResults.getOrNull(0) == PackageManager.PERMISSION_GRANTED
            toast(if (ok) "相册权限已给，打开照片、截图能用了" else "没给相册权限，打开照片、截图用不了")
        }
        if (showingSettings) refresh()
    }

    private fun refresh() {
        if (!::statusView.isInitialized) return
        val a11y = JarvisAccessibilityService.isRunning()
        val pm = getSystemService(PowerManager::class.java)
        val battery = pm?.isIgnoringBatteryOptimizations(packageName) == true
        statusView.text = buildString {
            appendLine("无障碍服务：${if (a11y) "已连接" else "未开启"}（悬浮球由它承载，无悬浮窗权限这回事）")
            appendLine("电池优化豁免：${if (battery) "已豁免" else "未豁免"}")
            appendLine("常驻服务：${if (JarvisForegroundService.running) "运行中" else "未运行"}")
            appendLine("悬浮球：${if (OrbController.isEnabled()) "已开启" else "已关闭"}")
            val keyOk = JarvisPrefs.getCustomKey(this@MainActivity).isNotBlank()
            appendLine("API Key：${if (keyOk) "已配置" else "未配置（对话会报错）"}")
            val asrStatus = OfflineAsr.modelStatus(this@MainActivity)
            val asrText = when (asrStatus) {
                "ready" -> "模型已就位"
                "downloading" -> "模型下载中…"
                else -> "模型未下载，首次使用时自动下载（约 190MB）"
            }
            appendLine("离线语音识别(sherpa-onnx)：$asrText")
            appendLine("语音合成：Edge TTS（云扬），需联网，无需 Key")
            if (a11y) append("无障碍详情：${JarvisAccessibilityService.status()}")
        }
        orbSwitch?.let {
            orbSwitchUpdating = true
            it.isChecked = OrbController.isEnabled()
            orbSwitchUpdating = false
        }
    }

    private fun btn(label: String, onClick: (View) -> Unit): Button =
        styleBtn(Button(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            setOnClickListener(onClick)
        }, false)

    // ---------- 批二十九：设置页样式 helper（只改外观，不动任何 prefs 键与回调） ----------

    private val SETTING_INPUT_BG = 0xFF1E1533.toInt()
    private val SETTING_STROKE = 0x2EFFFFFF

    /** 目录行：图标 + 标题 + 右箭头。 */
    // 真液态玻璃第 3 批：目录行改成真玻璃卡片（可点：行内容包进 LiquidGlassView，
    // 按压缩放仍贴在行上，0.97x/80ms——库自带的按压效果对包着的可点子视图不起作用，
    // 见第 2 批）。圆角 14dp（均匀，旧版就是单圆角）；行间 8dp 间距、横向内边距
    // 16dp、竖向内边距 14dp、文字字号颜色一律不动。
    private fun settingRow(icon: String, title: String, onClick: (View) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            // 背景改透明，玻璃由外面的 LiquidGlassView 给（见 glassWrapRow）。
            background = null
            setOnClickListener(onClick)
            attachPressScale(this)
        }
        row.addView(TextView(this).apply { text = icon; textSize = 24f })
        row.addView(TextView(this).apply {
            text = title; textSize = 16f; setTextColor(HudPalette.ICE)
            setPadding(dp(16), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(TextView(this).apply { text = "›"; textSize = 20f; setTextColor(0x8AFFFFFF.toInt()) })
        // 玻璃壳拿行原来的位置参数（整行宽 + 行间 8dp 间距），行内容在壳里 MATCH_PARENT 宽。
        return glassWrapRow(row, 14f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
    }

    /** 分组小标题：13sp 旋臂紫。 */
    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 13f; setTextColor(HudPalette.GALAXY_MID)
        setPadding(0, dp(20), 0, dp(6))
    }

    /** 按钮统一样式：primary = 旋臂紫实色，secondary = 深底描边。 */
    private fun styleBtn(b: Button, primary: Boolean): Button = b.apply {
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            if (primary) setColor(HudPalette.GALAXY_MID) else {
                setColor(SETTING_INPUT_BG)
                setStroke(dp(1), SETTING_STROKE)
            }
        }
        setTextColor(Color.WHITE)
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }

    private fun primaryBtn(label: String, onClick: (View) -> Unit): Button =
        styleBtn(Button(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
            setOnClickListener(onClick)
        }, true)

    /** 开关行：标题 + 说明 + Switch（选中态紫色）。初始值先设好再挂 listener，避免误触发；
     * onCreated 供悬浮球那处拿 Switch 引用（refresh 时同步状态用）。 */
    // 注意：onChecked 必须放最后一位（onCreated 之后），这样各处 switchRow(...) { checked -> ... }
    // 的尾随 lambda 才能绑定到 onChecked；若 onChecked 在前，尾随 lambda 会误绑到 onCreated 而编译失败。
    private fun switchRow(
        title: String, desc: String, initial: Boolean,
        onCreated: ((android.widget.Switch) -> Unit)? = null, onChecked: (Boolean) -> Unit
    ): View {
        // 真液态玻璃第 3 批：开关行改成真玻璃卡片（行本身不可点，只有 Switch 能拨，
        // 不加按压反馈——行为不变）。圆角 14dp（均匀）；横向内边距 16dp、竖向内边距
        // 10dp、文字字号颜色、Switch 本身一律不动。行间留 8dp 间距。
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            // 背景改透明，玻璃由外面的 LiquidGlassView 给（见 glassWrapRow）。
            background = null
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply { text = title; textSize = 15f; setTextColor(HudPalette.ICE) })
        if (desc.isNotEmpty()) texts.addView(TextView(this).apply {
            text = desc; textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(2), 0, 0)
        })
        row.addView(texts)
        val sw = android.widget.Switch(this).apply {
            isChecked = initial
            thumbTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(HudPalette.GALAXY_MID, 0xFF9E9E9E.toInt())
            )
            trackTintList = android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(HudPalette.withAlpha(HudPalette.GALAXY_MID, 0.5f), 0xFF616161.toInt())
            )
        }
        onCreated?.invoke(sw)
        sw.setOnCheckedChangeListener { _, checked -> onChecked(checked) }
        row.addView(sw)
        // 玻璃壳拿行原来的位置参数（整行宽 + 行间 8dp 间距），行内容在壳里 MATCH_PARENT 宽。
        return glassWrapRow(row, 14f).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
    }

    /** 分段选择行：标题 + 一排等宽按钮，选中不透明、未选中半透明（沿用唤醒严格度那排的做法）。 */
    private fun segmentedRow(title: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = title; textSize = 12f; setTextColor(0xB3FFFFFF.toInt()); setPadding(0, dp(8), 0, dp(4))
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // 选中态 alpha 现在落玻璃壳上（整颗药丸一起淡/亮，与旧版一致）；原 buttons 列表
        // 只用来改 alpha，改存壳列表。
        val wraps = ArrayList<LiquidGlassView>()
        options.forEachIndexed { i, label ->
            val b = styleBtn(Button(this).apply {
                text = label
                setOnClickListener {
                    onSelect(i)
                    wraps.forEachIndexed { j, w -> w.alpha = if (j == i) 1f else 0.5f }
                }
            }, false)
            // 真液态玻璃第 3 批：分段按钮是分页里的可点取值项，包进 LiquidGlassView
            // （圆角 12dp，与 styleBtn 原来的 12dp 一致）；文字色/内边距、选中态
            // alpha（1f/0.5f）一律不动；按压反馈仍走 attachPressScale。
            b.background = null
            attachPressScale(b)
            val wrap = glassWrapRow(b, 12f)
            wrap.alpha = if (i == selected) 1f else 0.5f
            wraps.add(wrap)
            row.addView(wrap, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = dp(8)
            })
        }
        col.addView(row)
        return col
    }

    /** 设置页内所有输入框统一样式：实色圆角深底。页面构建完统一扫一遍，
     * 免得十几个 EditText 创建处逐个改；只扫设置页子树，不动主界面输入框。 */
    private fun styleSettingsInputs(root: android.view.ViewGroup) {
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (c is EditText) {
                c.background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(SETTING_INPUT_BG)
                    setStroke(dp(1), SETTING_STROKE)
                }
                c.setPadding(dp(16), dp(12), dp(16), dp(12))
                c.setTextColor(HudPalette.ICE)
                c.setHintTextColor(0x66FFFFFF)
            } else if (c is android.view.ViewGroup) {
                styleSettingsInputs(c)
            }
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}

/**
 * 对话记录单例（Andee ChatHistory 同款，C14/L12）。
 *
 * 只记设备上亲眼见到的对话（用户说的话 / 助手回答 / 报错），不依赖任何 Activity 存活：
 * MainActivity 只从 snapshot() 读记录渲染气泡，onDestroy 置空回调也不丢记录，切后台回来
 * 回调重新接上后，语音回复照样进这个单例。
 *
 * - MAX_ENTRIES = 80，MAX_TEXT = 4000（约三屏中文）；
 * - 每次 add() 后 trim() 再 save()，整份写 filesDir/chat_history.json；
 * - save() 失败只记日志不丢内存；load() 兼容旧版裸数组格式。
 */
object ChatHistory {

    enum class Role { USER, ASSISTANT, ERROR }

    data class Entry(
        val id: Long,
        val ts: Long,
        val role: Role,
        val text: String,
    )

    const val MAX_ENTRIES = 80
    const val MAX_TEXT = 4000

    private const val TAG = "ChatHistory"
    private const val FILE_NAME = "chat_history.json"
    private const val KEY_ENTRIES = "entries"

    private var appContext: Context? = null
    private val lock = Any()
    private val entries = ArrayList<Entry>()
    private var nextId = 1L

    @Volatile
    private var listener: (() -> Unit)? = null

    /** init 即 load；重复调是 no-op。 */
    fun init(context: Context) {
        synchronized(lock) {
            if (appContext != null) return
            appContext = context.applicationContext
            load()
        }
        listener?.invoke()
    }

    fun setListener(l: (() -> Unit)?) {
        listener = l
    }

    /** 最早的在前——气泡按这个顺序渲染。 */
    fun snapshot(): List<Entry> = synchronized(lock) { ArrayList(entries) }

    fun addUser(text: String) = add(Role.USER, text)

    fun addAssistant(text: String) = add(Role.ASSISTANT, text)

    fun addError(text: String) = add(Role.ERROR, text)

    /** 清空对话（设置里「清空对话」用）：内存与落盘一起清，listener 收到后重渲染。 */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            save()
        }
        listener?.invoke()
    }

    private fun add(role: Role, text: String) {
        if (appContext == null) return
        val clean = text.trim().let {
            if (it.length > MAX_TEXT) it.take(MAX_TEXT) + "…" else it
        }
        if (clean.isEmpty()) return
        synchronized(lock) {
            entries.add(Entry(nextId++, System.currentTimeMillis(), role, clean))
            trim()
            save()
        }
        listener?.invoke()
    }

    /** 调用方持有 lock。 */
    private fun trim() {
        while (entries.size > MAX_ENTRIES) entries.removeAt(0)
    }

    private fun file(): File? = appContext?.let { File(it.filesDir, FILE_NAME) }

    /** 调用方持有 lock。save 失败只记日志，不丢内存里的记录。 */
    private fun save() {
        val f = file() ?: return
        runCatching {
            val arr = JSONArray()
            for (e in entries) {
                arr.put(
                    JSONObject()
                        .put("id", e.id)
                        .put("ts", e.ts)
                        .put("role", e.role.name)
                        .put("text", e.text)
                )
            }
            f.writeText(JSONObject().put(KEY_ENTRIES, arr).toString())
        }.onFailure { Log.w(TAG, "history: save failed: ${it.message}") }
    }

    /** 调用方持有 lock。兼容旧版裸数组格式（[{id, ts, role, text}, …]）。 */
    private fun load() {
        val f = file() ?: return
        if (!f.exists()) return
        runCatching {
            val raw = f.readText().trim()
            val bare = if (raw.startsWith("[")) JSONArray(raw) else null
            val root = if (bare == null) JSONObject(raw) else null
            val arr = bare ?: root!!.optJSONArray(KEY_ENTRIES) ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val role = runCatching { Role.valueOf(o.optString("role")) }.getOrNull() ?: continue
                val id = o.optLong("id")
                entries.add(Entry(id, o.optLong("ts"), role, o.optString("text")))
                if (id >= nextId) nextId = id + 1
            }
        }.onFailure {
            Log.w(TAG, "history: load failed, starting empty: ${it.message}")
            entries.clear()
        }
    }
}
