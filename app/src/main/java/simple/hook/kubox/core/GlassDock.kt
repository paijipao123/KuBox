package simple.hook.kubox.core

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.RuntimeShader
import android.os.Build
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Outline
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.Choreographer
import android.view.ViewConfiguration
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 功能四:悬浮胶囊毛玻璃底栏(第一期,默认关)。
 *
 * 定位依据(recon + v0.2.1 真机 dump,酷狗 20.9.4):
 * - com.kugou.android.app.additionalui.AdditionalLayout(FrameLayout):
 *   同时装底栏与迷你播放条;自带 getMainBottomBarView()/
 *   getPlayingBarView()/setMainBottomBarRoot(View),类名直达;
 * - 真机结构:AdditionalLayout > LinearLayout > (PlayingBarRootLayout
 *   播放条 + BottomTabView > BottomMainTabLayout 原底栏),
 *   另有 BottomBackgroundView 底栏/播放条背景层、CompactPlayingBarView;
 * - 底栏 item 类名以 BottomTabItemView 结尾,会被隐藏的两个是
 *   VipTabBottomTabItemView(会员专区)/ShortPlayBottomTabItemView(视频);
 * - XTingMainFragment.onMainTabChanged(I) 同步选中态。
 *
 * v0.2.1 紧急修复(v0.2.0 真机闪退/卡死):旧版 hook 了
 * AdditionalLayout 未声明的 onAttachedToWindow,HookUtil 爬到
 * android.view.View,全进程每个 View attach 都触发全树扫描+日志。
 * 红线(保持不变):HookUtil 不爬框架类;只 hook AdditionalLayout
 * 自行声明的方法;开关关零 hook;挂载尝试有界;日志降噪。
 *
 * v0.2.2 真机反馈修复:
 * 1. 胶囊条目内建隐藏过滤:克隆时按类名/文案 + 同一份隐藏开关过滤
 *    视频/会员专区,不依赖 BottomTabHook 的配置层时序(真机上
 *    isCanShowTab 拦截晚于胶囊挂载,旧版把两个 tab 都克隆进胶囊);
 * 2. 胶囊锚点避开播放条:bottomMargin = 播放条顶到根底部的距离
 *    + 间距,播放条 layout 变化时跟随(旧版写死 14dp,压在播放条上);
 * 3. 隐藏原底栏时连 BottomTabView 容器一起 GONE 塌陷,并把
 *    BottomBackgroundView 背景层高度收至播放条高,消除底部白块
 *    占位;「5.5折」类折扣气泡(会员 tab 角标/运营浮层)一并隐藏,
 *    扫描严格排除播放条子树,绝不误伤播放条。
 *
 * v0.2.3 真机反馈修复(v0.2.2 胶囊悬到屏幕中部+大白块):
 * v0.2.2 的锚点用「播放条顶到根底部的距离」算 bottomMargin,
 * 背景层又按量到的播放条高反复改高,两者经 layout 回调互相
 * 污染形成反馈环(真机日志:播放条高 196->432->784,胶囊被顶
 * 到屏幕中间,白块即被撑到 784px 的 BottomBackgroundView)。
 * 本版打破反馈环:播放条高度只认其自身 measuredHeight,隐藏
 * 原底栏之前量一次锁定,带合理上限,后续只允许小幅修正且
 * 总修正量有界,禁止单调爬升;背景层固定收至播放条
 * LayoutParams 高度(真机 148px),一次到位、幂等,不再按
 * 量测值反复改高;胶囊 bottomMargin = 锁定播放条高 + 间距。
 *
 * 做法(镜像法):原底栏容器 GONE,模块自绘悬浮胶囊,条目文案从
 * 原 item 的 TextView 复制,点击转发原 item.performClick()。
 * 任何一步失败都恢复原底栏(fail-soft 底线:识别不到就安静放弃,
 * 绝不影响酷狗正常使用)。
 *
 * v0.2.4 用户四点需求(前三点在此文件,第四点顶部栏见 TopTabHook):
 * 1. 胶囊与播放条互换位置:胶囊贴底悬浮(bottomMargin 12dp),
 *    播放条与背景层用固定 translationY 上移一整个胶囊区高度
 *    (常量 dp,不量测、不改 layout,无反馈环);restore 还原 0。
 * 2. 按钮放大:条目大号文字药丸,最小 96x56dp,字号 16。
 * 3. 真液态玻璃:LiquidGlassDrawable 自绘——背景实时采样
 *    (root.draw 时临时隐藏胶囊,1/8 降采样截胶囊后方区域,
 *    节流刷新且耗时自适应停用)+ 高饱和透光 + 顶部镜面高光
 *    渐变 + 边缘亮描边 + 底部内阴影;采样失败降级为半透明
 *    玻璃渐变,绝不卡死。
 *
 * v0.2.5 真机打磨(用户「感觉好怪啊」):
 * 1. 胶囊收细长:条目高 56->50dp、内边距收紧,总高约 60dp,
 *    宽度按内容自适应;选中态改白色透光玻璃药丸+黑字加粗,
 *    不再是占一半的实心浅蓝大块;
 * 2. 播放条悬浮圆角:播放条与背景层左右留 12dp 边距、圆角
 *    20dp 裁剪,不再是整条米色矩形压内容;歌名关跑马灯滚动
 *    (真机截图「Wait」只剩「it」即滚动中途),省略号截断保
 *    开头完整。边距只动横向,不改高度/量测,无反馈环;
 *    restore 逐一还原边距/圆角/文字状态。
 *
 * v0.2.6 真机反馈修复(用户「这也不是真液态玻璃啊」+歌名仍被遮):
 * 1. AGSL RuntimeShader 液态玻璃(API 33+,他 Android 17):以
 *    背景采样 bitmap 为输入,shader 做边缘透镜折射位移(越靠
 *    边缘采样坐标越向内弯折)+ RGB 色散错位 + 顶部镜面高光 +
 *    边缘亮描边 + 饱和提升;编译/运行失败降级回 v0.2.5 的
 *    LiquidGlassDrawable 渐变配方。选中药丸共用同一采样,
 *    同样 shader 玻璃化。采样周期/自适应停用不变,有界。
 * 2. 播放条歌名仍被专辑图盖住开头:关跑马灯没解决根因,本版
 *    量专辑图右缘,把歌名/歌手 TextView 左边距推到专辑图右侧
 *    完整显示;KG12PlayingBarAvatarAnimView 唱片动画与专辑图
 *    错位露出橙色半圆并遮歌名,一并把其中心对齐专辑图中心
 *    (translation 位移,原值存档 restore 还原)。
 *
 * v0.2.7 真机反馈修复(用户「还是一大坨」):胶囊变深黑椭圆。
 * 根因疑似 BitmapShader localMatrix 坐标映射方向与预期相反,
 * shader 采样被 clamp 到采样图边缘暗像素,整块发黑;且亮度
 * 自适应又压暗 tint。本版:采样坐标改由 shader uniform 显式
 * 计算((fragCoord-origin+offset)/降采样倍数),不用 localMatrix;
 * tint 固定浅色透光并设亮度下限(与浅色目标混 55%),绝不
 * 整块变黑,白底靠细深描边+投影区分。折射/色散保留。
 *
 * v0.2.8 按用户 Liquid Glass 设计规则重做质感:透镜折射为核
 * 心、不是毛玻璃——采样降采样 1/8->1/2,shader 中心区域零
 * 偏移零模糊,下层文字清晰可辨,只在边缘带(约 14dp)内做
 * 折射弯折+轻微色散;边缘白色高光随时间沿轮廓缓慢漂移
 * (time uniform,约 25fps 有界刷新,二级页/不可见停);表面
 * 极淡环境色映射(采样平均色),浅 tint+亮度下限保留不黑坨。
 *
 * v0.2.9 真机大修(用户「这踏马又是啥阴间」):胶囊又大又灰
 * 又不透明。根因:captureBackdrop 在 scale+translate 后
 * clipRect(0,0,胶囊宽,高),clip 区域被变换到画布外,采样图
 * 基本是空的(透明黑),shader 再叠亮度下限 0.72 就成了灰坨。
 * 本版 clip 改用 root 坐标系的胶囊矩形;去掉亮度下限、tint
 * 混入大幅降低,中间真通透;胶囊总高收至约 54dp;elevation
 * 大幅降低消除侧边灰色投影带;二级页改轮询 FragmentStackView
 * 栈顶判断(onFragmentPause 在压栈式二级页不触发);歌名全
 * 面关跑马灯+去重;续播提示条按文案「上次播放到」避让。
 *
 * v0.3.0 替换式挂载(用户提议,APK 反编译确认结构):
 * AdditionalLayout(FrameLayout) > LinearLayout(N/w) >
 * PlayingBarRootLayout + BottomTabView(FrameLayout,字段 f=
 * BottomMainTabLayout,getTabLayout()/getTing()/getMine());
 * BottomTabView 自行重写 setVisibility(I),BottomBackgroundView
 * 有 setClipToPlayingBar(Z)。胶囊不再悬浮盖在 AdditionalLayout
 * 上,而是插进 BottomTabView 的父 LinearLayout、占它原来的
 * index,原容器 GONE 在流内塌陷。由此删掉一整类悬浮 bug:
 * 播放条不用 translationY 上移、背景层不用塌陷算高、胶囊
 * 锚点不用量测(布局系统自己排,播放条天然在胶囊上方)、
 * 二级页显隐镜像宿主对 BottomTabView 的 setVisibility
 * (压栈轮询保留作兜底)。结构对不上(父容器不是流式布局)
 * 时回退 v0.2.9 悬浮挂载,不硬来。玻璃采样坐标改按
 * getLocationInWindow 差值算,嵌套多深都对。
 *
 * v0.3.1 真液态玻璃+动效(用户「没有动效,完全不是 iOS 那种」):
 * 1. 根因修复:旧采样只截 AdditionalLayout 本身,胶囊后方在该
 *    容器里是透明黑,shader 以 0.92 alpha 画出来就是黑坨、黑字
 *    压黑底。改截整窗 rootView(decor)胶囊后方真实内容;
 * 2. 中心真通透:shader 中心 alpha 低(真实内容直接透出),
 *    只边缘带 alpha 升高并做透镜折射弯折+色散,细白高光随
 *    time 沿轮廓漂移;选中药丸为高亮白玻璃;
 * 3. 动效:选中药丸在胶囊内滑动(弹簧 Overshoot 过冲+拉伸+
 *    纵向 squash 的 Duang 感),按压缩放回弹,选中文字放大,
 *    胶囊入场/回主 tab 弹出动画;
 * 4. 文字对比度按采样亮度自适应:暗底白字、亮底黑字。
 *
 * v0.3.3 真机逐帧修复(视频+截图):
 * 1. 大圆角描边框罩内容:播放条容器本身很高,给它套带 stroke
 *    的玻璃背景=描边画在容器外框上;背景层也可能多实例只藏了
 *    一个。改:播放条容器清背景无描边,玻璃只套高度合理的内层
 *    条身;所有 BottomBackgroundView 实例全隐藏+清 outline。
 * 2. 胶囊中心 alpha 0.08 太透,后面歌名透出来与「首页」打架:
 *    中心升至 0.38 磨砂,tint 加重,药丸 0.70。
 * 3. 原版底栏闪现约 1s:BottomTabView 构造后即 alpha=0,
 *    setMainBottomBarRoot before 先藏,挂载同步执行+短重试,
 *    识别失败不再消耗尝试次数。
 * 4. 从播放/二级页返回胶囊弹跳:显隐恢复不再播入场动画,
 *    只首次挂载与切 tab 药丸滑动有动效。
 * v0.3.8 真机反馈(按住药丸不突出框外/背景不是液态玻璃):
 * 1. 药丸被父容器 clipChildren 裁在胶囊框内,且按住不动时
 *    press 根本不触发(只有拖动/切 tab),松手 shrink 又被
 *    onDragSelect 的 animate=false 瞬间重置。改:祖先链全
 *    unclip、press 放大 1.34+上浮+投影、DOWN 即 pop、
 *    松手保留弹簧 shrink。
 * 2. 染色离散跳变(nearestPos 整块跳蓝)改连续覆盖度插值,
 *    药丸盖到哪蓝到哪。
 * 3. 背景根因:胶囊在流内占位,后方是纯色底,采样再准也
 *    折射不出东西。改采样窗口上移一整个播放条+胶囊高,
 *    截列表滚动内容当 backdrop,中心 alpha 提到能看见
 *    折射内容但 tint 仍近零(不毛)。
 * v0.3.9 五层材质(用户 HTML 调试台定参:圆角28/高54/斜面14/
 * 按压1.11x1.33/上浮3/模糊6/药丸模糊比0.42/折射18/药丸折射
 * 倍率1.15/色散0.20/饱和172%/回位弹簧185·ζ0.68/跟手·按压300):
 * 低清采样两遍盒模糊预柔化(中心柔、边缘清),SDF 折射
 * smoothstep 衰减+圆角强直边弱,色散只四角,自适应极淡 tint,
 * 顶部宽高光随药丸走+Fresnel rim+底部内阴影+外软投影,药丸
 * 独立材质(更透、折射更强、模糊更轻)。
 */
object GlassDock {

    private const val TAG = "GlassDock"
    private const val CLS_ADDITIONAL = "com.kugou.android.app.additionalui.AdditionalLayout"
    private const val CLS_MAIN_FRAGMENT = "com.kugou.android.app.tabting.XTingMainFragment"
    private const val CLS_BOTTOM_TAB_VIEW =
        "com.kugou.android.app.additionalui.playingbar.BottomTabView"
    private const val CAPSULE_TAG = "kubox_glass_capsule"

    /** 全进程挂载尝试上限:超过就彻底放弃,本进程不再重试。 */
    private const val MAX_ATTEMPTS = 3
    /** 两次尝试最小间隔,防回调连发。 */
    private const val MIN_ATTEMPT_INTERVAL_MS = 2_000L
    /** 兜底扫描的深度/节点上限,保证单次扫描有界。 */
    private const val MAX_SCAN_DEPTH = 4
    private const val MAX_SCAN_NODES = 300
    /** DEBUG dump 行数上限。 */
    private const val MAX_DUMP_LINES = 60
    /** 胶囊贴底安全间距(dp,v0.2.4 互换位置后胶囊在最底部)。 */
    private const val CAPSULE_BOTTOM_DP = 12
    /** 胶囊条目最小高度(dp,v0.2.5 收细长,触摸区仍够大)。 */
    private const val ITEM_MIN_HEIGHT_DP = 44
    /** 胶囊上下内边距(dp),胶囊总高约 60dp。 */
    private const val CAPSULE_PAD_V_DP = 5
    /** 胶囊与上移后播放条之间的间距(dp)。 */
    private const val GAP_BELOW_PLAYER_DP = 8
    /**
     * 播放条上移量(dp):胶囊总高(44+5*2=54)+贴底间距+间隙。
     * 纯常量,不参与量测/layout,杜绝 v0.2.2 式反馈环。
     */
    private const val PLAYER_SHIFT_DP =
        ITEM_MIN_HEIGHT_DP + CAPSULE_PAD_V_DP * 2 + CAPSULE_BOTTOM_DP + GAP_BELOW_PLAYER_DP
    /** 背景采样周期(ms):节流刷新液态玻璃后方内容。 */
    /** v0.3.4 实时采样:Choreographer 每 vsync 采一次(自适应降帧)。 */
    private const val CAPTURE_INTERVAL_MS = 16L
    /**
     * 背景采样降采样倍数(v0.2.8):1/2。旧版 1/8 放大即重度
     * 模糊,违背「中间通透、下层文字清晰」;1/2 下中心区域
     * 文字/图形可辨,折射只在 shader 边缘带内发生。采样时
     * clip 到胶囊区域,只光栅化胶囊后方,耗时仍有界。
     */
    private const val CAPTURE_DOWNSCALE = 2
    /** 随动高光刷新间隔(ms):约 25fps 上限,只重绘胶囊小区域。 */
    private const val HIGHLIGHT_INTERVAL_MS = 33L
    /** 单次采样耗时上限(ms):连续超限则停用周期采样,只在刷新时采。 */
    private const val CAPTURE_SLOW_MS = 60L
    /**
     * 播放条高度合理上限(dp,另受根高度 15% 约束取小):真机
     * PlayingBarRootLayout measuredHeight=196px(density 3,约 65dp)。
     * 量到超过上限必是被背景/占位污染的假值(v0.2.2 量到 784px),
     * 直接忽略,绝不拿去算锚点或改背景高。
     */
    private const val MAX_PLAYER_HEIGHT_DP = 96
    /** 播放条高度合理下限(dp):太小说明还没 layout 好,不锁定。 */
    private const val MIN_PLAYER_HEIGHT_DP = 32
    /** 锁定后允许的总修正幅度(dp):相对首次锁定值,防逐步爬升。 */
    private const val MAX_ANCHOR_CORRECTION_DP = 12

    /** 折扣气泡文案(如「5.5折」):会员 tab 角标/运营浮层识别。 */
    private val DISCOUNT_REGEX = Regex("^\\d+(\\.\\d+)?折$")

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var capsule: CapsuleLayout? = null
    @Volatile private var originalBar: View? = null
    /** v0.3.0 替换式:被胶囊占位的原底栏容器(BottomTabView)。 */
    @Volatile private var replacedContainer: View? = null
    /** 胶囊实际父容器:替换式=原底栏的父 LinearLayout,悬浮回退=root。 */
    @Volatile private var capsuleParent: ViewGroup? = null
    @Volatile private var replacementMode = false
    /** 我们自己藏原容器时置位,防 setVisibility 镜像误判宿主意图。 */
    @Volatile private var suppressVisibilityMirror = false
    /** BottomBackgroundView 原 clipToPlayingBar 值,restore 还原。 */
    @Volatile private var bgOrigClipToPlayer: Boolean? = null
    @Volatile private var bgOrigVisibility: Int = View.VISIBLE
    @Volatile private var bgOrigAlpha: Float = 1f
    @Volatile private var bgHiddenLogged = false
    @Volatile private var attachedRoot: ViewGroup? = null
    @Volatile private var itemViews: List<View> = emptyList()
    /** 胶囊条目在原底栏全部条目中的下标(选中态索引映射用)。 */
    @Volatile private var itemOriginalIndices: List<Int> = emptyList()
    @Volatile private var currentLabels: List<String> = emptyList()
    @Volatile private var selectedCapsulePos: Int = 0
    /** 药丸当前中心(胶囊坐标),连续染色用。 */
    @Volatile private var lastPillCenterX: Float = 0f

    /** 被我们隐藏的 view(原底栏容器/折扣气泡),restore 时逐一还原。 */
    private val hiddenViews = mutableListOf<View>()
    /** BottomBackgroundView 原始 LayoutParams.height,restore 时还原。 */
    @Volatile private var bgView: View? = null
    @Volatile private var bgOriginalHeight: Int = ViewGroup.LayoutParams.WRAP_CONTENT
    @Volatile private var playerView: View? = null
    /**
     * 锁定的播放条高度(px,0=未锁定):隐藏原底栏之前量一次定住,
     * 锚点与背景塌陷只认它,不再用会被 layout 污染的实时量测。
     */
    @Volatile private var lockedPlayerHeightPx: Int = 0
    /** 首次锁定值,后续修正不得偏离它超过 MAX_ANCHOR_CORRECTION_DP。 */
    @Volatile private var initialPlayerHeightPx: Int = 0
    /** 锁定值对应的播放条实例,实例变了才允许重新锁定(仍受上限约束)。 */
    @Volatile private var lockedPlayer: View? = null
    /** BottomBackgroundView 固定目标高度(px,0=未定):定一次,幂等执行。 */
    @Volatile private var bgTargetHeightPx: Int = 0
    private val warnedBadMeasure = AtomicBoolean(false)
    /** 已做悬浮圆角样式的播放条/背景层实例(v0.2.5),restore 还原。 */
    @Volatile private var styledPlayer: View? = null
    @Volatile private var styledBg: View? = null
    private var playerOrigMargins: IntArray? = null
    private var bgOrigMargins: IntArray? = null
    @Volatile private var playerOrigElevation: Float = 0f
    private var playerOrigBg: Drawable? = null
    private var coverOrigScale: FloatArray? = null
    private var styledCover: View? = null
    /** 歌名等 TextView 原状态(ellipsize/isSelected),关跑马灯后还原用。 */
    private val savedTextStates =
        mutableListOf<Triple<TextView, TextUtils.TruncateAt?, Boolean>>()
    @Volatile private var layoutListener: View.OnLayoutChangeListener? = null
    @Volatile private var listenerPlayer: View? = null
    @Volatile private var bgOriginalGravity: Int = Gravity.NO_GRAVITY

    /** 液态玻璃背景 drawable(胶囊 background),采样结果喂给它。 */
    @Volatile private var glassDrawable: LiquidGlassDrawable? = null
    /** 选中药丸玻璃 drawable(v0.2.6),与胶囊共用同一份背景采样。 */
    @Volatile private var pillDrawable: LiquidGlassDrawable? = null
    /** 最近一次背景采样(GlassDock 持有所有权,换新时回收旧的)。 */
    @Volatile private var lastBackdrop: Bitmap? = null
    /** 歌名 TextView 原左边距/左内边距,推开遮挡后 restore 还原。 */
    private val savedTitleMargins = mutableListOf<Triple<TextView, Int, Int>>()
    /** 已做歌名避让的播放条实例(量不到时下次 reposition 再试)。 */
    @Volatile private var titleFixedFor: View? = null
    /** 唱片动画 view 原 translation,对齐专辑图后 restore 还原。 */
    @Volatile private var avatarAnimView: View? = null
    private var avatarOrigTranslation: FloatArray? = null
    /** 周期采样是否停用(采样太慢时自适应关掉,只留刷新时采样)。 */
    @Volatile private var periodicCaptureOff = false
    @Volatile private var slowCaptureCount = 0
    @Volatile private var captureScheduled = false
    /** 随动高光刷新链是否已排(v0.2.8),防重复排任务。 */
    @Volatile private var highlightScheduled = false
    @Volatile private var frameLoopOn = false
    private var frameSkip = 0
    private var frameCount = 0
    private var captureCostEma = 0f
    private var reuseBmp: Bitmap? = null
    private var reuseCanvas: Canvas? = null
    /** v0.3.9 预模糊 backdrop(与 reuseBmp 同尺寸,复用不新建)。 */
    private var blurBmp: Bitmap? = null
    private var blurPixels: IntArray? = null
    private var blurTmp: IntArray? = null
    private val capLocArr = IntArray(2)
    private val rootLocArr = IntArray(2)
    private var captureSeq = 0
    /** 玻璃模式日志只打一次(AGSL/降级+采样是否成功)。 */
    private val loggedGlassMode = AtomicBoolean(false)
    /** 二级页轮询节流时间戳。 */
    @Volatile private var lastPageCheckMs = 0L
    /** 续播提示条 view(主 tab 页避让胶囊,二级页放行)。 */
    private val resumeViews = mutableListOf<View>()
    /** 被去重隐藏的重复歌名 TextView,restore 还原。 */
    private val hiddenDupTitles = mutableListOf<TextView>()
    /** v0.3.3 构造期就 alpha=0 防闪现的原底栏,restore 还原。 */
    private val earlyHiddenViews = mutableListOf<View>()
    /** v0.3.3 被玻璃化的播放条内层条身原背景,restore 还原。 */
    private val styledInnerBgs = mutableListOf<Pair<View, Drawable?>>()
    private val savedMarqueeRepeat = mutableListOf<Pair<TextView, Int>>()

    /** 当前是否主 tab 页(v0.2.6):二级页藏胶囊、播放条贴底。 */
    @Volatile private var mainPageVisible = true
    @Volatile private var lastVisibilityChangeMs = 0L
    private val attempts = AtomicInteger(0)
    private val gaveUp = AtomicBoolean(false)
    private val warnedOnce = AtomicBoolean(false)
    private val dumpedOnce = AtomicBoolean(false)
    @Volatile private var lastAttemptMs = 0L
    @Volatile private var pendingPosted = false

    fun install(cl: ClassLoader) {
        // 开关关:一个 hook 都不装,零开销(改开关需重启酷狗,设置页已注明)
        if (!Prefs.get(Prefs.KEY_GLASS_DOCK)) {
            KuLog.i(TAG, "悬浮胶囊底栏未开启,不装 hook")
            return
        }
        var n = 0
        // v0.3.3 提前 hook 防原版底栏闪现:BottomTabView 一构造
        // 就 alpha=0(还没上树/首帧绘制前),挂载成功后由
        // hideOriginalBar 正式 GONE;挂载失败 restore 还原 alpha。
        n += HookUtil.hookConstructor(cl, CLS_BOTTOM_TAB_VIEW, after = { param ->
            val v = param.thisObject as? View ?: return@hookConstructor
            v.alpha = 0f
            if (!earlyHiddenViews.contains(v)) earlyHiddenViews.add(v)
        })
        // 背景层构造即藏,防大圆角椭圆/描边首帧露面
        n += HookUtil.hookConstructor(
            cl,
            "com.kugou.android.app.additionalui.playingbar.BottomBackgroundView",
            after = { param ->
                val v = param.thisObject as? View ?: return@hookConstructor
                v.alpha = 0f
                v.background = null
                v.elevation = 0f
                if (!earlyHiddenViews.contains(v)) earlyHiddenViews.add(v)
            }
        )
        // AdditionalLayout 自行声明的方法:底栏根 view 被设置时触发,
        // 参数即底栏容器,类名直达,不用扫树。触发次数天然有界。
        n += HookUtil.hook(cl, CLS_ADDITIONAL, "setMainBottomBarRoot", 1,
            before = { param ->
                // 宿主把原底栏塞进来之前先 alpha=0,首帧不闪原版
                (param.args.getOrNull(0) as? View)?.let { bar ->
                    bar.alpha = 0f
                    if (!earlyHiddenViews.contains(bar)) earlyHiddenViews.add(bar)
                }
                null
            },
            after = { param ->
                val root = param.thisObject as? ViewGroup ?: return@hook
                val bar = param.args.getOrNull(0) as? View
                scheduleAttach(root, bar)
            })
        // 兜底触发点:同样是 AdditionalLayout 自行声明的方法,焦点变化才触发。
        n += HookUtil.hook(cl, CLS_ADDITIONAL, "onWindowFocusChanged", 1, after = { param ->
            val hasFocus = param.args.getOrNull(0) as? Boolean ?: return@hook
            if (!hasFocus) return@hook
            val root = param.thisObject as? ViewGroup ?: return@hook
            scheduleAttach(root, null)
        })
        // 选中态同步 + 顺带刷新(宿主切 tab 可能重显底栏/气泡,压回去)
        n += HookUtil.hook(cl, CLS_MAIN_FRAGMENT, "onMainTabChanged", 1, after = { param ->
            val idx = (param.args.getOrNull(0) as? Number)?.toInt() ?: return@hook
            mainHandler.post {
                setSelectedFromHost(idx)
                attachedRoot?.let { refreshMounted(it) }
            }
        })
        // 主 tab 页显隐(v0.2.6 用户要求:二级页不要胶囊):
        // XTingMainFragment 自行声明 onFragmentPause/Resume,
        // 进二级页 pause、回主 tab resume,信号干净有界
        // v0.3.6 同步执行:post 延一帧会让原容器与胶囊同占流内
        // 一帧,胶囊被顶高再落下=返回弹一下。hook 在主线程直接跑。
        n += HookUtil.hook(cl, CLS_MAIN_FRAGMENT, "onFragmentPause", 0, after = {
            runOnMain { setMainPageVisible(false, "onFragmentPause") }
        })
        n += HookUtil.hook(cl, CLS_MAIN_FRAGMENT, "onFragmentResume", 0, after = {
            runOnMain { setMainPageVisible(true, "onFragmentResume") }
        })
        // v0.3.0 二级页显隐镜像:BottomTabView 自行重写
        // setVisibility(I)(反编译确认),宿主进二级页藏底栏、
        // 回主 tab 显底栏都走它。胶囊占了它的位置,就跟随
        // 同一信号;宿主要显时胶囊显、原容器仍由我们压回 GONE。
        n += HookUtil.hook(cl, CLS_BOTTOM_TAB_VIEW, "setVisibility", 1, after = { param ->
            if (suppressVisibilityMirror) return@hook
            val target = param.thisObject as? View ?: return@hook
            if (target !== replacedContainer) {
                // 挂载前宿主显原底栏:alpha 压住防闪,等胶囊接管
                if (capsule == null && Prefs.get(Prefs.KEY_GLASS_DOCK)) {
                    target.alpha = 0f
                    if (!earlyHiddenViews.contains(target)) {
                        earlyHiddenViews.add(target)
                    }
                }
                return@hook
            }
            val vis = (param.args.getOrNull(0) as? Number)?.toInt() ?: return@hook
            runOnMain {
                if (vis == View.VISIBLE) {
                    setMainPageVisible(true, "BottomTabView.setVisibility(VISIBLE)")
                    // 宿主刚把原容器显出来,压回去,位置是胶囊的
                    suppressVisibilityMirror = true
                    try { target.visibility = View.GONE; target.alpha = 0f }
                    finally { suppressVisibilityMirror = false }
                } else {
                    setMainPageVisible(false, "BottomTabView.setVisibility($vis)")
                }
            }
        })
        KuLog.i(TAG, "GlassDock 安装完成,hook 点 $n")
    }

    /**
     * 主 tab 页/二级页切换:二级页隐藏胶囊、播放条 translationY
     * 归零贴底;回主 tab 恢复胶囊+播放条上移。防抖:状态没变
     * 零操作;日志记录显隐原因。
     */
    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    private fun setMainPageVisible(visible: Boolean, reason: String) {
        if (mainPageVisible == visible && capsule != null) return
        mainPageVisible = visible
        lastVisibilityChangeMs = SystemClock.uptimeMillis()
        val cap = capsule ?: return
        cap.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            // v0.3.3 从播放/二级页返回不重播入场动画(真机弹跳
            // 一下很出戏):直接落定。动效只留首次挂载+切 tab。
            cap.animate().cancel()
            cap.alpha = 1f; cap.scaleX = 1f; cap.scaleY = 1f
            cap.translationY = 0f
        } else {
            cap.animate().cancel()
            cap.alpha = 1f; cap.scaleX = 1f; cap.scaleY = 1f; cap.translationY = 0f
        }
        // 续播提示条只在主 tab 页避让胶囊,二级页放行
        resumeViews.forEach {
            it.visibility = if (visible) View.GONE else View.VISIBLE
            it.alpha = if (visible) 0f else 1f
        }
        // 歌词浮动层只在主 tab 页避让胶囊,二级页放行
        hiddenViews.filter {
            it.javaClass.name.contains("PlayerLyricFloatingButtonLayout") ||
                it.javaClass.name.contains("IPlayerLyricFloatMenuView")
        }.forEach {
            it.visibility = if (visible) View.GONE else View.VISIBLE
            it.alpha = if (visible) 0f else 1f
        }
        val root = attachedRoot
        if (root != null) {
            reposition(root)
            if (visible) {
                // v0.3.6 返回过渡期不做整窗采样(卡顿源),落定后补采
                scheduleHighlightLoop(root)
                mainHandler.postDelayed({
                    if (mainPageVisible && capsule != null) captureBackdrop(root)
                }, 420)
            }
        }
        KuLog.i(
            TAG,
            if (visible) "回主 tab 页,胶囊显示($reason)"
            else "进二级页,胶囊隐藏、播放条贴底($reason)"
        )
    }

    /**
     * 挂载触发(v0.3.3):同步先试一次(不等下一帧,原版不闪),
     * 没就绪再短间隔有界重试 120/350/800ms。合并连发。
     */
    private fun scheduleAttach(root: ViewGroup, barHint: View?) {
        if (gaveUp.get() && capsule == null) return
        synchronized(this) {
            if (pendingPosted) return
            pendingPosted = true
        }
        try {
            tryAttach(root, barHint)
        } finally {
            synchronized(this) { pendingPosted = false }
        }
        if (capsule == null && !gaveUp.get()) {
            for (delay in longArrayOf(120L, 350L, 800L)) {
                mainHandler.postDelayed({
                    if (capsule == null && !gaveUp.get()) {
                        tryAttach(root, barHint)
                    }
                }, delay)
            }
        }
    }

    private fun tryAttach(root: ViewGroup, barHint: View?) {
        try {
            if (!Prefs.get(Prefs.KEY_GLASS_DOCK)) return
            // 已挂载且根没变:只做轻量刷新(条目变化/气泡重现/位置跟随),
            // 不计尝试次数,绝不全树重扫挂载流程
            if (capsule != null && attachedRoot === root && capsule?.parent === capsuleParent) {
                refreshMounted(root)
                return
            }
            if (gaveUp.get()) return
            dumpTreeOnce(root)
            val bar = identifyBottomBar(root, barHint)
            if (bar == null) {
                // v0.3.3 底栏还没就绪不算失败、不消耗次数,
                // 短重试/下个触发点再来(旧版 3 次耗尽+2s 间隔
                // 正是原版底栏闪现约 1s 的原因)
                KuLog.d(TAG, "底栏未就绪,稍后重试")
                return
            }
            val now = System.currentTimeMillis()
            if (now - lastAttemptMs < 300L) return
            lastAttemptMs = now
            if (attempts.incrementAndGet() > MAX_ATTEMPTS) {
                gaveUp.set(true)
                warnOnce("胶囊挂载尝试已达上限 $MAX_ATTEMPTS 次,本进程放弃(原底栏保持原样)")
                restoreEarlyHidden()
                return
            }
            // 换了根/底栏:先恢复旧的再挂新的
            if (capsule != null) restore()
            originalBar = bar
            attachedRoot = root
            val ctx = root.context
            val cap = buildCapsule(ctx)
            // v0.3.0 替换式挂载:占 BottomTabView 在父 LinearLayout
            // 里的原 index。父容器是流式布局才成立;对不上就回退
            // v0.2.9 悬浮挂到 AdditionalLayout,不硬来。
            val container = if (bar.javaClass.name.endsWith(".BottomTabView")) bar
                else findAncestor(bar, root) {
                    it.javaClass.name.endsWith(".BottomTabView")
                } ?: bar
            val flowParent = container.parent as? LinearLayout
            val flowIndex = flowParent?.indexOfChild(container) ?: -1
            if (flowParent != null && flowParent !== root && flowIndex >= 0) {
                replacementMode = true
                replacedContainer = container
                capsuleParent = flowParent
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(ctx, ITEM_MIN_HEIGHT_DP + CAPSULE_PAD_V_DP * 2)
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(ctx, GAP_BELOW_PLAYER_DP)
                    bottomMargin = dp(ctx, CAPSULE_BOTTOM_DP)
                }
                flowParent.addView(cap, flowIndex, lp)
                KuLog.i(
                    TAG,
                    "替换式挂载:胶囊插入 ${flowParent.javaClass.simpleName}" +
                        " index=$flowIndex(原 ${container.javaClass.simpleName} 位置," +
                        "原高=${container.height}px lpH=${container.layoutParams?.height})"
                )
            } else {
                replacementMode = false
                replacedContainer = null
                capsuleParent = root
                val lp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(ctx, ITEM_MIN_HEIGHT_DP + CAPSULE_PAD_V_DP * 2)
                ).apply {
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(ctx, CAPSULE_BOTTOM_DP)
                }
                root.addView(cap, lp)
                KuLog.w(TAG, "父容器非流式布局,回退悬浮挂载 container=${container.javaClass.simpleName} parent=${container.parent?.javaClass?.simpleName}")
            }
            capsule = cap
            unclipAncestors(cap)
            cap.post { unclipAncestors(cap) }
            if (!rebuildItems(root)) return // rebuild 失败已 restore
            // v0.3.4 无入场动画:直接落定,杜绝返回/挂载弹跳
            cap.alpha = 1f; cap.scaleX = 1f; cap.scaleY = 1f
            cap.translationY = 0f
            // 隐藏原底栏之前先找播放条并锁定其高度:隐藏动作会触发
            // layout,之后量到的尺寸可能已被背景/占位污染(v0.2.2
            // 反馈环),锁定值是锚点与背景塌陷的唯一依据。
            playerView = findPlayerView(root)
            lockPlayerMetrics(root)
            hideOriginalBar(root, bar)
            attachLayoutListeners(root)
            reposition(root)
            // 隐藏底栏后播放条会下移,等 layout 落定再校准一次(有界,仅一次)
            cap.post { enforceHidden(); reposition(root); captureBackdrop(root) }
            cap.postDelayed({ enforceHidden(); reposition(root) }, 600)
            cap.postDelayed({ enforceHidden(); reposition(root) }, 1500)
            schedulePeriodicCapture(root)
            scheduleHighlightLoop(root)
            KuLog.i(
                TAG,
                "胶囊已挂载(${if (replacementMode) "替换式" else "悬浮回退"}),条目 ${itemViews.size} 个 ${currentLabels}," +
                    "原底栏已隐藏塌陷,播放条=${playerView?.javaClass?.simpleName}"
            )
            KuLog.count("$TAG.attached")
        } catch (t: Throwable) {
            KuLog.e(TAG, "胶囊挂载失败,恢复原底栏", t)
            restore()
            if (attempts.get() >= MAX_ATTEMPTS) gaveUp.set(true)
        }
    }

    /**
     * 已挂载时的轻量刷新(焦点变化/切 tab 触发,次数天然有界):
     * 条目集合变了就重建(仍走内建隐藏过滤),宿主重显的底栏容器/
     * 折扣气泡再压回去,胶囊位置按播放条当前位置校准。
     */
    private fun refreshMounted(root: ViewGroup) {
        try {
            if (capsule == null || attachedRoot !== root) return
            checkMainPage(root)
            val bar = originalBar ?: return
            val labels = filteredItems(bar).map { it.second }
            if (labels.isNotEmpty() && labels != currentLabels) {
                KuLog.i(TAG, "底栏条目变化 $currentLabels -> $labels,重建胶囊")
                if (!rebuildItems(root)) return
            }
            if (playerView == null) playerView = findPlayerView(root)
            // 已锁定则只做有界小幅修正;未锁定(挂载时没量到)在此补锁
            lockPlayerMetrics(root)
            hideOriginalBar(root, bar)
            capsule?.let { unclipAncestors(it) }
            attachLayoutListeners(root)
            reposition(root)
            // 切 tab/焦点变化后内容变了,刷新一次玻璃背景采样
            captureBackdrop(root)
            schedulePeriodicCapture(root)
            scheduleHighlightLoop(root)
        } catch (t: Throwable) {
            KuLog.e(TAG, "胶囊刷新异常(保持现状)", t)
        }
    }

    /** 药丸按住要突出胶囊框外:祖先链 clip 全关,否则父容器
     *  LinearLayout 默认 clipChildren=true 把突出部分裁掉。 */
    private fun unclipAncestors(cap: View) {
        var v: View? = cap
        while (v != null) {
            if (v is ViewGroup) {
                v.clipChildren = false
                v.clipToPadding = false
            }
            v.clipToOutline = false
            v = v.parent as? View
        }
    }

    private fun warnOnce(msg: String) {
        if (warnedOnce.compareAndSet(false, true)) KuLog.w(TAG, msg)
    }

    // ---------- 隐藏原底栏 / 白块塌陷 / 折扣气泡 ----------

    /**
     * 隐藏原底栏并塌陷占位:
     * 1. 优先隐藏 bar 的 BottomTabView 祖先容器(GONE 后在父
     *    LinearLayout 里高度塌陷为 0,播放条下移贴底),找不到才
     *    只隐藏 bar 本身——只藏 bar 会留下容器白块(v0.2.1 真机);
     * 2. BottomBackgroundView 背景层高度收至播放条高,消除背景白块
     *    (播放条区域的背景保留,不塌播放条);
     * 3. 折扣气泡一并隐藏(见 hidePromoBubbles)。
     * 幂等:刷新时重复调用只补压宿主重显的部分。
     */
    private fun hideOriginalBar(root: ViewGroup, bar: View) {
        val before = hiddenViews.size
        val container = findAncestor(bar, root) {
            it.javaClass.name.endsWith(".BottomTabView")
        } ?: bar
        hideView(container)
        if (container !== bar) hideView(bar)
        // 防藏错对象:有界扫描树内所有底栏容器一并隐藏(排除播放条子树)。
        // v0.2.1 只藏了识别到的那一个,真机原底栏仍可见——可能识别到
        // 的是未上树的副本,或可见底栏是另一个实例。
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH + 1) return
            if (v === capsule || isPlayerClass(v.javaClass.name)) return
            val name = v.javaClass.name
            if (name.endsWith(".BottomTabView") || name.endsWith(".BottomMainTabLayout")) {
                hideView(v)
            }
            // 酷狗歌词浮动层(v0.2.6 真机粉色浮条与胶囊重叠):
            // 胶囊挂载期间隐藏避让,restore 时随 hiddenViews 还原
            if (mainPageVisible &&
                (name.contains("PlayerLyricFloatingButtonLayout") ||
                    name.contains("IPlayerLyricFloatMenuView"))
            ) {
                if (v.visibility == View.VISIBLE) {
                    KuLog.i(TAG, "隐藏歌词浮动层避让胶囊: ${v.javaClass.simpleName}")
                }
                hideView(v)
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        // 条目本身也藏:容器被宿主恢复时条目仍不可见。
        // 胶囊点击转发 performClick 不受 GONE 影响。
        collectTabItems(bar).forEach { hideView(it) }
        if (hiddenViews.size > before) {
            KuLog.i(
                TAG,
                "已隐藏原底栏相关 view ${hiddenViews.size - before} 个: " +
                    hiddenViews.takeLast(hiddenViews.size - before)
                        .joinToString { it.javaClass.simpleName }
            )
        }
        enforceHidden()
        collapseBackground(root)
        hidePromoBubbles(root)
        hideResumeBar(root)
    }

    /**
     * 续播提示条「上次播放到这首歌:…」(v0.2.9 真身确认,不是
     * 歌词浮层):主 tab 页与胶囊/播放条重叠时隐藏避让,二级页
     * 放行。可能挂在 AdditionalLayout 之外,从 rootView 有界
     * BFS 按文案定位,向上收至文案不多的祖先,不误伤播放条。
     */
    private fun hideResumeBar(root: ViewGroup) {
        if (!mainPageVisible) return
        val decor = root.rootView ?: root
        var budget = 2500
        val queue = ArrayDeque<Pair<View, Int>>()
        queue.add(decor to 0)
        while (queue.isNotEmpty() && budget-- > 0) {
            val (v, depth) = queue.removeFirst()
            if (depth > 14 || v === capsule) continue
            if (v is TextView) {
                val text = v.text?.toString().orEmpty()
                if (text.contains("上次播放到")) {
                    var target: View = v
                    var p = v.parent as? ViewGroup
                    while (p != null && p !== decor && subtreeTextCount(p) <= 3 &&
                        !containsTabOrPlayer(p)
                    ) {
                        target = p
                        p = p.parent as? ViewGroup
                    }
                    if (!resumeViews.contains(target)) {
                        resumeViews.add(target)
                        KuLog.i(TAG, "隐藏续播提示条避让胶囊: ${target.javaClass.simpleName}")
                    }
                    hideView(target)
                    return
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) queue.add(v.getChildAt(i) to depth + 1)
            }
        }
    }

    /**
     * 二级页判断(v0.2.9):onFragmentPause 在压栈式二级页(如
     * 我喜欢列表,FragmentStackView 压新页、主 Fragment 不
     * pause)不触发,胶囊照样压在播放条上。改轮询视图栈:
     * 沿父链找 FragmentStackView,若其最上层可见全屏子 view
     * 不是含 AdditionalLayout 的那一支,即二级页。节流 400ms,
     * 由采样/高光链驱动,状态变化才打日志。找不到栈时保持
     * hook 信号的现状,不乱翻。
     */
    private fun checkMainPage(root: ViewGroup) {
        val now = System.currentTimeMillis()
        if (now - lastPageCheckMs < 400) return
        lastPageCheckMs = now
        try {
            var childOnPath: View = root
            var p = root.parent as? ViewGroup
            var stack: ViewGroup? = null
            var homeBranch: View? = null
            while (p != null) {
                val name = p.javaClass.name
                if (name.endsWith(".FragmentStackView")) {
                    stack = p
                    homeBranch = childOnPath
                    break
                }
                childOnPath = p
                p = p.parent as? ViewGroup
            }
            val st = stack ?: return
            var topVisible: View? = null
            for (i in 0 until st.childCount) {
                val c = st.getChildAt(i)
                if (c.visibility == View.VISIBLE && c.width > 0 &&
                    c.height > root.height / 2
                ) topVisible = c
            }
            val isMain = topVisible == null || topVisible === homeBranch
            if (isMain != mainPageVisible) {
                setMainPageVisible(
                    isMain,
                    "栈顶=${topVisible?.javaClass?.simpleName} 主支=${homeBranch?.javaClass?.simpleName}"
                )
            }
        } catch (t: Throwable) {
            KuLog.d(TAG, "二级页判断异常: ${t.javaClass.simpleName}")
        }
    }

    private fun hideView(v: View) {
        // 藏被替换的原容器是我们自己的动作,别让 setVisibility
        // 镜像把它误判成宿主要进二级页
        if (v === replacedContainer) suppressVisibilityMirror = true
        try {
            if (v.visibility != View.GONE) v.visibility = View.GONE
        } finally {
            if (v === replacedContainer) suppressVisibilityMirror = false
        }
        // 双保险:宿主若把 visibility 恢复回来,alpha 0 仍不可见,
        // 再由 layout 回调 enforceHidden 把 GONE 压回去(不占位)
        if (v.alpha != 0f) v.alpha = 0f
        if (!hiddenViews.contains(v)) hiddenViews.add(v)
    }

    /**
     * 维持隐藏:宿主后续布局/切 tab 可能恢复原底栏 visibility
     * (v0.2.1 真机:日志说已隐藏,截图里原底栏透过半透明胶囊
     * 还看得见)。在根 layout 回调与刷新时有界地压回 GONE;
     * 无变化时零操作,不会形成 layout 循环。
     */
    private fun enforceHidden() {
        for (v in hiddenViews) {
            // 续播提示条/歌词浮动层二级页放行,只在主 tab 页避让
            if (!mainPageVisible && resumeViews.contains(v)) continue
            if (!mainPageVisible &&
                (v.javaClass.name.contains("PlayerLyricFloatingButtonLayout") ||
                    v.javaClass.name.contains("IPlayerLyricFloatMenuView"))
            ) continue
            if (v === replacedContainer) suppressVisibilityMirror = true
            try {
                if (v.visibility != View.GONE) v.visibility = View.GONE
            } finally {
                if (v === replacedContainer) suppressVisibilityMirror = false
            }
            if (v.alpha != 0f) v.alpha = 0f
        }
    }

    /** 在 bar 到 root 的父链上找满足条件的祖先(不含 root 本身)。 */
    private fun findAncestor(bar: View, root: ViewGroup, pred: (View) -> Boolean): View? {
        var p = bar.parent as? View
        while (p != null && p !== root) {
            if (pred(p)) return p
            p = p.parent as? View
        }
        return null
    }

    /**
     * BottomBackgroundView:AdditionalLayout 直属的底栏背景层。
     * 原高度覆盖「播放条+底栏」区域(真机 376=播放区 148+底栏
     * 228),底栏隐藏后多出的部分就是白块。固定收至锁定目标高度
     * (播放条 LayoutParams 高,真机 148px),一次到位、幂等:
     * 目标值定死后不再随量测变化,宿主若把高度改回去也只是
     * 重新压回同一固定值,不会形成 v0.2.2 那种越改越大的反馈环。
     * 目标未定(还没量到播放条)时先不动,等 refresh 补锁后再收。
     */
    private fun collapseBackground(root: ViewGroup) {
        if (replacementMode) {
            // 替换式:胶囊在流内占原底栏高度区,背景层高度不用动
            // (原高正好盖播放条+底栏区),只请宿主把背景裁到播放
            // 条区(setClipToPlayingBar,反编译确认存在),胶囊后方
            // 透出内容,玻璃才有东西可折射。原值存档 restore 还原。
            val bg = bgView ?: findDirectChild(root) {
                it.javaClass.name.endsWith(".BottomBackgroundView")
            } ?: return
            if (bgView == null) {
                bgView = bg
                bgOriginalHeight = bg.layoutParams?.height
                    ?: ViewGroup.LayoutParams.WRAP_CONTENT
                bgOriginalGravity =
                    (bg.layoutParams as? FrameLayout.LayoutParams)?.gravity
                        ?: Gravity.NO_GRAVITY
                bgOrigClipToPlayer =
                    HookUtil.call(bg, "getClipToPlayingBar") as? Boolean
                bgOrigVisibility = bg.visibility
                bgOrigAlpha = bg.alpha
            }
            // v0.3.2 用户明确:底部背景层是大圆角椭圆黑块裁内容,
            // 直接全透明。无条件 setClip(true)(旧版 getter 返回
            // null 时从不调用,是椭圆还在的原因之一),再整层
            // INVISIBLE+alpha0+清 background,胶囊/播放条边缘后
            // 透出滚动内容。播放条自带背景,不依赖此层。
            try {
                bg.javaClass.getMethod(
                    "setClipToPlayingBar", Boolean::class.javaPrimitiveType
                ).invoke(bg, true)
            } catch (t: Throwable) {
                KuLog.w(TAG, "setClipToPlayingBar 调用失败: ${t.javaClass.simpleName}")
            }
            // 树内所有 BottomBackgroundView 实例一并藏(旧版只藏
            // 直属第一个,另一个实例的描边框罩在内容上)
            var bgBudget = MAX_SCAN_NODES
            fun hideBg(v: View, depth: Int) {
                if (bgBudget-- <= 0 || depth > MAX_SCAN_DEPTH + 2) return
                if (v.javaClass.name.endsWith(".BottomBackgroundView")) {
                    v.visibility = View.INVISIBLE
                    v.alpha = 0f
                    v.background = null
                    v.foreground = null
                    v.elevation = 0f
                    v.clipToOutline = false
                    v.outlineProvider = ViewOutlineProvider.BACKGROUND
                    if (v is ViewGroup) {
                        v.clipChildren = true
                        for (i in 0 until v.childCount) {
                            val c = v.getChildAt(i)
                            c.background = null
                            c.foreground = null
                            c.elevation = 0f
                        }
                    }
                    return
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) hideBg(v.getChildAt(i), depth + 1)
                }
            }
            hideBg(root, 0)
            if (bg.visibility != View.INVISIBLE) bg.visibility = View.INVISIBLE
            if (bg.alpha != 0f) bg.alpha = 0f
            bg.background = null
            bg.foreground = null
            bg.clipToOutline = false
            bg.outlineProvider = ViewOutlineProvider.BACKGROUND
            if (!bgHiddenLogged) {
                bgHiddenLogged = true
                KuLog.i(TAG, "BottomBackgroundView 已全透明隐藏 origClip=$bgOrigClipToPlayer origVis=$bgOrigVisibility")
            }
            return
        }
        val bg = bgView ?: findDirectChild(root) {
            it.javaClass.name.endsWith(".BottomBackgroundView")
        } ?: return
        if (bgView == null) {
            bgView = bg
            bgOriginalHeight = bg.layoutParams?.height
                ?: ViewGroup.LayoutParams.WRAP_CONTENT
            bgOriginalGravity = (bg.layoutParams as? FrameLayout.LayoutParams)?.gravity
                ?: Gravity.NO_GRAVITY
        }
        if (bgTargetHeightPx <= 0) {
            if (playerView == null) playerView = findPlayerView(root)
            lockPlayerMetrics(root)
        }
        var target = bgTargetHeightPx
        if (target <= 0) return
        // 原高本就更小则不放大,避免反向制造白块
        if (bgOriginalHeight > 0 && bgOriginalHeight < target) target = bgOriginalHeight
        val lp = bg.layoutParams ?: return
        if (lp.height != target) {
            lp.height = target
            // 贴底锚定:高度收小后仍盖住播放条区域,不悬在上方
            if (lp is FrameLayout.LayoutParams) {
                lp.gravity = (lp.gravity and Gravity.HORIZONTAL_GRAVITY_MASK) or Gravity.BOTTOM
            }
            bg.layoutParams = lp
            KuLog.d(TAG, "BottomBackgroundView 高度固定收至 ${target}px(原 $bgOriginalHeight)")
        }
    }

    private fun findDirectChild(root: ViewGroup, pred: (View) -> Boolean): View? {
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (pred(c)) return c
        }
        return null
    }

    /**
     * 隐藏折扣气泡(如「5.5折」,会员 tab 角标/运营浮层,真机上位于
     * 原底栏容器之外,藏底栏藏不掉它)。仅在隐藏会员专区开关开时
     * 执行。有界扫描,严格排除:胶囊自身、播放条子树、原底栏子树。
     * 隐藏对象向上收至「子树内只有这一处文案」的最高祖先,不误伤
     * 同容器里的其它元素。
     */
    private fun hidePromoBubbles(root: ViewGroup) {
        if (!Prefs.get(Prefs.KEY_HIDE_VIP_TAB)) return
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH + 2) return
            if (v === capsule || v === originalBar) return
            if (isPlayerClass(v.javaClass.name)) return
            if (v is TextView) {
                val text = v.text?.toString()?.trim().orEmpty()
                if (DISCOUNT_REGEX.matches(text)) {
                    var target: View = v
                    var p = v.parent as? ViewGroup
                    while (p != null && p !== root && subtreeTextCount(p) <= 1 &&
                        !containsTabOrPlayer(p)
                    ) {
                        target = p
                        p = p.parent as? ViewGroup
                    }
                    if (target.visibility != View.GONE) {
                        KuLog.i(TAG, "隐藏折扣气泡「$text」(${target.javaClass.simpleName})")
                    }
                    hideView(target)
                    return
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
    }

    /** 子树内非空 TextView 数量(有界),气泡祖先收拢判定用。 */
    private fun subtreeTextCount(v: View): Int {
        var count = 0
        var budget = 60
        fun walk(x: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            if (x is TextView && !x.text.isNullOrBlank()) count++
            if (x is ViewGroup) for (i in 0 until x.childCount) walk(x.getChildAt(i), depth + 1)
        }
        walk(v, 0)
        return count
    }

    private fun containsTabOrPlayer(v: View): Boolean {
        var budget = 60
        fun walk(x: View, depth: Int): Boolean {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return false
            val name = x.javaClass.name
            if (name.endsWith("BottomTabItemView") || isPlayerClass(name)) return true
            if (x is ViewGroup) {
                for (i in 0 until x.childCount) if (walk(x.getChildAt(i), depth + 1)) return true
            }
            return false
        }
        return walk(v, 0)
    }

    private fun isPlayerClass(name: String): Boolean =
        name.contains("PlayingBar") || name.contains("CompactPlayingBarView")

    // ---------- 播放条定位 / 胶囊锚点 ----------

    /**
     * 找当前可见的迷你播放条:优先 PlayingBarRootLayout(真机 dump
     * 中 vis=0 的那个),其次 getPlayingBarView() 直达,最后
     * CompactPlayingBarView。只认可见且有高度的候选。
     */
    private fun findPlayerView(root: ViewGroup): View? {
        val candidates = mutableListOf<View>()
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            val name = v.javaClass.name
            if (name.endsWith(".PlayingBarRootLayout") ||
                name.endsWith(".CompactPlayingBarView")
            ) {
                candidates.add(v)
                return // 不进播放条子树
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        (HookUtil.call(root, "getPlayingBarView") as? View)?.let { candidates.add(it) }
        return candidates.firstOrNull { it.visibility == View.VISIBLE && it.height > 0 }
            ?: candidates.firstOrNull { it.visibility == View.VISIBLE }
    }

    /**
     * 锁定播放条指标(锚点与背景塌陷的唯一量测入口):
     * - 只认播放条自身的 measuredHeight(退回 height),绝不用
     *   「播放条顶到根底距离」这类会被背景/占位污染的量;
     * - 合理区间 [MIN, min(MAX_DP, 根高 15%)],区间外视为量错
     *   直接忽略(v0.2.2 反馈环量到的 432/784px 在此被挡下);
     * - 首次量到合理值即锁定;后续只允许相对首次值 ±12dp 内的
     *   小幅修正,总修正量有界,禁止逐步单调爬升;
     * - 背景层固定目标高度在此一并定死:优先播放条
     *   LayoutParams 高(真机 148px),不合理则用锁定高度。
     */
    private fun lockPlayerMetrics(root: ViewGroup) {
        val player = playerView ?: return
        if (lockedPlayer !== player) {
            // 播放条实例换了(如切到 CompactPlayingBarView):允许
            // 重新锁定,但仍受同一上限约束,最坏也只是贴底悬浮
            lockedPlayer = player
            lockedPlayerHeightPx = 0
            initialPlayerHeightPx = 0
            bgTargetHeightPx = 0
        }
        val ctx = root.context
        val minPx = dp(ctx, MIN_PLAYER_HEIGHT_DP)
        var capPx = dp(ctx, MAX_PLAYER_HEIGHT_DP)
        if (root.height > 0) capPx = minOf(capPx, root.height * 15 / 100)
        if (capPx < minPx) capPx = minPx
        val measured = player.measuredHeight.takeIf { it > 0 } ?: player.height
        if (measured in minPx..capPx) {
            if (lockedPlayerHeightPx <= 0) {
                lockedPlayerHeightPx = measured
                initialPlayerHeightPx = measured
                KuLog.i(TAG, "播放条高度锁定 ${measured}px(上限 ${capPx}px)")
            } else {
                val slack = dp(ctx, MAX_ANCHOR_CORRECTION_DP)
                val corrected = measured.coerceIn(
                    initialPlayerHeightPx - slack,
                    initialPlayerHeightPx + slack
                )
                if (corrected != lockedPlayerHeightPx) {
                    lockedPlayerHeightPx = corrected
                    KuLog.d(TAG, "播放条锁定高度小幅修正为 ${corrected}px")
                }
            }
        } else if (measured > capPx && warnedBadMeasure.compareAndSet(false, true)) {
            KuLog.w(
                TAG,
                "播放条量测 ${measured}px 超上限 ${capPx}px,视为污染忽略" +
                    "(锁定值=${lockedPlayerHeightPx}px)"
            )
        }
        if (bgTargetHeightPx <= 0 && lockedPlayerHeightPx > 0) {
            val lpH = player.layoutParams?.height ?: -1
            bgTargetHeightPx = if (lpH in minPx..capPx) lpH else lockedPlayerHeightPx
            KuLog.d(TAG, "BottomBackgroundView 固定目标高度 ${bgTargetHeightPx}px")
        }
    }

    /**
     * 互换位置后的锚点(v0.2.4):胶囊贴底悬浮(bottomMargin 固定
     * 12dp),播放条与背景层用固定 translationY 上移一整个胶囊区
     * (PLAYER_SHIFT_DP 常量)。translationY 只影响绘制/触摸,
     * 不改 layout、不参与量测,layout 回调反复进来只是幂等
     * 零操作,不会重演 v0.2.2 反馈环。播放条高度锁定逻辑保留,
     * 仍供背景层固定塌陷使用。
     */
    private fun reposition(root: ViewGroup) {
        val cap = capsule ?: return
        if (replacementMode) {
            // 替换式:位置由父 LinearLayout 排,播放条/背景层零偏移,
            // 只同步显隐与背景裁剪、播放条样式。无量测无锚点。
            lockPlayerMetrics(root)
            val wantVis = if (mainPageVisible) View.VISIBLE else View.GONE
            if (cap.visibility != wantVis) cap.visibility = wantVis
            playerView?.let { if (it.translationY != 0f) it.translationY = 0f }
            bgView?.let { if (it.translationY != 0f) it.translationY = 0f }
            collapseBackground(root)
            styleFloatingPlayer(root)
            return
        }
        val lp = cap.layoutParams as? FrameLayout.LayoutParams ?: return
        lockPlayerMetrics(root)
        val margin = dp(root.context, CAPSULE_BOTTOM_DP)
        if (kotlin.math.abs(lp.bottomMargin - margin) > 1) {
            lp.bottomMargin = margin
            cap.layoutParams = lp
            KuLog.d(TAG, "胶囊锚点 bottomMargin=${margin}px(贴底)")
        }
        // 二级页:胶囊藏、播放条不偏移贴底(v0.2.6)
        val wantVis = if (mainPageVisible) View.VISIBLE else View.GONE
        if (cap.visibility != wantVis) cap.visibility = wantVis
        val shift = if (mainPageVisible) -dp(root.context, PLAYER_SHIFT_DP).toFloat()
        else 0f
        playerView?.let { if (it.translationY != shift) it.translationY = shift }
        bgView?.let { if (it.translationY != shift) it.translationY = shift }
        // 背景层压回固定目标高度(幂等,无变化零操作)
        collapseBackground(root)
        // collapseBackground 可能刚找到 bgView,补上上移
        bgView?.let { if (it.translationY != shift) it.translationY = shift }
        // 播放条悬浮圆角+歌名关跑马灯(幂等,实例没变零操作)
        styleFloatingPlayer(root)
    }

    /**
     * 播放条悬浮圆角(v0.2.5):播放条与背景层左右各留 12dp、
     * 圆角 20dp 裁剪,观感与下方胶囊成套,不再是整条矩形。
     * 只动横向边距与裁剪,不改高度、不参与量测,无反馈环;
     * 边距变更触发的 layout 回调进来时实例已样式化,零操作。
     * 歌名跑马灯关闭:真机截图歌名滚动中途被专辑图遮住一截,
     * 改省略号截断保证开头完整显示。原状态全存,restore 还原。
     */
    private fun styleFloatingPlayer(root: ViewGroup) {
        val player = playerView
        if (player != null && styledPlayer !== player) {
            restorePlayerStyle()
            styledPlayer = player
            playerOrigMargins = marginsOf(player)
            playerOrigElevation = player.elevation
            playerOrigBg = player.background
            // v0.3.3 播放条容器可能很高(罩住下半屏),给它套
            // 带描边背景=大圆角框罩内容。容器只清背景/裁剪,
            // 玻璃套到高度合理的内层条身上,全程无 stroke。
            val playerHdp = player.height / player.context.resources.displayMetrics.density
            if (playerHdp in 36f..96f) {
                applyFloatingShape(player)
                player.background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(player.context, 20).toFloat()
                    setColor(Color.argb(110, 24, 28, 40))
                }
            } else {
                player.background = null
                player.foreground = null
                player.clipToOutline = false
                player.outlineProvider = ViewOutlineProvider.BACKGROUND
                KuLog.i(TAG, "播放条容器高 ${playerHdp}dp,清背景防大框,玻璃套内层")
            }
            styleInnerPlayerBar(player)
            if (player is ViewGroup) {
                player.clipChildren = true
                player.clipToPadding = true
            }
            // v0.2.9 侧边灰带:播放条 elevation 投影在左右边缘
            // 形成灰色竖带,归零(圆角裁剪保留)
            player.elevation = 0f
            KuLog.i(
                TAG,
                "灰带排查 player=${player.javaClass.simpleName} " +
                    "elevation=${playerOrigElevation}->0 " +
                    "bg=${bgView?.javaClass?.simpleName} " +
                    "bgElevation=${bgView?.elevation} " +
                    "capsuleElevation=${capsule?.elevation}"
            )
            stopTitleMarquee(player)
        }
        val bg = bgView
        if (bg != null && styledBg !== bg && !replacementMode) {
            styledBg = bg
            bgOrigMargins = marginsOf(bg)
            applyFloatingShape(bg)
            // 灰条防御(v0.2.6):背景层不投影、子 view 不溢出裁剪,
            // 边距与播放条一致,避免左边缘露灰色占位/阴影条
            bg.elevation = 0f
            if (bg is ViewGroup) {
                bg.clipChildren = true
                bg.clipToPadding = true
            }
        }
        // 内层条身首次量不到尺寸时下次 reposition 再试
        if (player != null && styledInnerBgs.isEmpty()) {
            styleInnerPlayerBar(player)
        }
        // 歌名避让+唱片动画对齐:量不到(未 layout)时下次再试,
        // 成功后 titleFixedFor 定住,不重复扫描
        if (player != null && titleFixedFor !== player) {
            if (fixTitleOverlap(player)) titleFixedFor = player
        }
    }

    /**
     * 播放条内层条身玻璃化(v0.3.3):找宽度接近播放条、高度
     * 36-90dp 且自带背景的内层 view,把实心深色背景换成半透明
     * 玻璃(无描边)。原背景存档 restore 还原。
     */
    private fun styleInnerPlayerBar(player: View) {
        if (player !is ViewGroup || player.width <= 0) return
        val ctx = player.context
        var budget = 160
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > 6) return
            if (v !== player && v.visibility == View.VISIBLE &&
                v.background != null &&
                v.width > player.width * 0.8f &&
                v.height in dp(ctx, 36)..dp(ctx, 90)
            ) {
                if (styledInnerBgs.none { it.first === v }) {
                    styledInnerBgs.add(v to v.background)
                    v.background = android.graphics.drawable.GradientDrawable()
                        .apply {
                            cornerRadius = dp(ctx, 20).toFloat()
                            setColor(Color.argb(110, 24, 28, 40))
                        }
                    v.elevation = 0f
                    KuLog.i(
                        TAG,
                        "播放条内层玻璃化 ${v.javaClass.simpleName} " +
                            "${v.width}x${v.height}px"
                    )
                }
                return
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(player, 0)
    }

    /** 还原构造期防闪隐藏(挂载放弃/恢复时原版底栏要回来)。 */
    private fun restoreEarlyHidden() {
        earlyHiddenViews.forEach {
            if (!hiddenViews.contains(it)) {
                it.alpha = 1f
                if (it.visibility == View.INVISIBLE) it.visibility = View.VISIBLE
            }
        }
        earlyHiddenViews.clear()
    }

    /**
     * 歌名避让专辑图 + 唱片动画对齐(v0.2.6):真机关跑马灯后
     * 歌名开头仍被专辑图盖住(「Wait」只剩后半),且
     * KG12PlayingBarAvatarAnimView 唱片动画与专辑图错位露出
     * 橙色半圆遮歌名。做法:有界扫描播放条子树,找专辑图
     * (左侧方形 ImageView 类)右缘,把左缘在其左侧的歌名/歌手
     * TextView 左边距推到专辑图右侧+8dp;唱片动画中心用
     * translation 对齐专辑图中心,只露合理边缘。原值存档还原。
     * 返回 false 表示还没量到尺寸,调用方下次 reposition 再试。
     */
    private fun fixTitleOverlap(player: View): Boolean {
        if (player.width <= 0 || player.height <= 0) return false
        val ctx = player.context
        val playerLoc = IntArray(2)
        player.getLocationInWindow(playerLoc)
        var cover: View? = null
        var coverRight = 0
        var avatarAnim: View? = null
        val texts = mutableListOf<TextView>()
        var budget = 160
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > 7) return
            if (v !== player && v.visibility == View.VISIBLE) {
                val name = v.javaClass.name
                val loc = IntArray(2)
                v.getLocationInWindow(loc)
                val relLeft = loc[0] - playerLoc[0]
                if (name.contains("PlayingBarAvatarAnimView")) {
                    avatarAnim = v
                } else if (v is android.widget.ImageView &&
                    v.width in dp(ctx, 28)..dp(ctx, 96) &&
                    v.height in dp(ctx, 28)..dp(ctx, 96) &&
                    relLeft in -dp(ctx, 8)..dp(ctx, 40)
                ) {
                    val right = relLeft + v.width
                    if (right > coverRight) {
                        coverRight = right
                        cover = v
                    }
                }
                if (v is TextView && !v.text.isNullOrBlank() && v.width > 0) {
                    texts.add(v)
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(player, 0)
        val coverView = cover ?: return false
        if (coverRight <= 0) return false
        // v0.3.2 封面收进条内:缩至条高-12dp,圆角裁剪,不上下凸出
        run {
            val maxH = (player.height - dp(ctx, 12)).coerceAtLeast(dp(ctx, 24))
            if (coverView.height > maxH) {
                if (styledCover !== coverView) {
                    styledCover = coverView
                    coverOrigScale = floatArrayOf(coverView.scaleX, coverView.scaleY)
                }
                val s = maxH.toFloat() / coverView.height
                coverView.scaleX = s; coverView.scaleY = s
                coverRight = (coverRight - coverView.width * (1f - s) / 2).toInt()
            }
            val r = dp(ctx, 10).toFloat()
            coverView.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, r)
                }
            }
            coverView.clipToOutline = true
            KuLog.i(TAG, "播放条封面收进条内 cover=${coverView.width}x${coverView.height} playerH=${player.height}")
        }
        // 唱片动画中心对齐专辑图中心(位移有界,防量错飞走)
        avatarAnim?.let { anim ->
            if (anim.width > 0 && anim.height > 0) {
                val aLoc = IntArray(2)
                val cLoc = IntArray(2)
                anim.getLocationInWindow(aLoc)
                coverView.getLocationInWindow(cLoc)
                val dx = (cLoc[0] + coverView.width / 2) - (aLoc[0] + anim.width / 2)
                val dy = (cLoc[1] + coverView.height / 2) - (aLoc[1] + anim.height / 2)
                val cap = dp(ctx, 64)
                if (kotlin.math.abs(dx) in 1..cap || kotlin.math.abs(dy) in 1..cap) {
                    if (avatarAnimView !== anim) {
                        avatarAnimView = anim
                        avatarOrigTranslation =
                            floatArrayOf(anim.translationX, anim.translationY)
                    }
                    anim.translationX += dx.coerceIn(-cap, cap)
                    anim.translationY += dy.coerceIn(-cap, cap)
                    KuLog.d(TAG, "唱片动画对齐专辑图 dx=${dx}px dy=${dy}px")
                }
            }
        }
        // 重复歌名去重(v0.2.9):同文案多份只留第一份显示
        val seenTexts = mutableSetOf<String>()
        for (tv in texts) {
            val t = tv.text?.toString()?.trim().orEmpty()
            if (t.isEmpty()) continue
            if (!seenTexts.add(t) && tv.visibility == View.VISIBLE) {
                tv.visibility = View.GONE
                if (!hiddenDupTitles.contains(tv)) hiddenDupTitles.add(tv)
                KuLog.i(TAG, "隐藏重复歌名 view「$t」")
            }
        }
        // 歌名/歌手:左缘被专辑图盖住的 TextView 推到其右侧
        val targetLeft = coverRight + dp(ctx, 10)
        var moved = 0
        for (tv in texts) {
            val loc = IntArray(2)
            tv.getLocationInWindow(loc)
            val relLeft = loc[0] - playerLoc[0]
            // 只处理左侧歌名区:左缘在专辑图右缘左侧、且不是右侧按钮文案
            if (relLeft >= targetLeft) continue
            if (relLeft > dp(ctx, 120)) continue
            val delta = (targetLeft - relLeft).coerceAtMost(dp(ctx, 96))
            if (delta <= 0) continue
            val lp = tv.layoutParams as? ViewGroup.MarginLayoutParams
            if (lp != null) {
                if (savedTitleMargins.none { it.first === tv }) {
                    savedTitleMargins.add(Triple(tv, lp.leftMargin, tv.paddingLeft))
                }
                lp.leftMargin += delta
                tv.layoutParams = lp
                moved++
            } else {
                if (savedTitleMargins.none { it.first === tv }) {
                    savedTitleMargins.add(Triple(tv, -1, tv.paddingLeft))
                }
                tv.setPadding(
                    tv.paddingLeft + delta, tv.paddingTop,
                    tv.paddingRight, tv.paddingBottom
                )
                moved++
            }
        }
        if (moved > 0) {
            KuLog.i(TAG, "播放条歌名避让专辑图:推开 $moved 处,专辑图右缘=${coverRight}px")
        }
        return true
    }

    private fun marginsOf(v: View): IntArray? {
        val lp = v.layoutParams as? ViewGroup.MarginLayoutParams ?: return null
        return intArrayOf(lp.leftMargin, lp.topMargin, lp.rightMargin, lp.bottomMargin)
    }

    private fun applyFloatingShape(v: View) {
        val m = dp(v.context, 12)
        (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            if (lp.leftMargin != m || lp.rightMargin != m) {
                lp.leftMargin = m
                lp.rightMargin = m
                v.layoutParams = lp
            }
        }
        val radius = dp(v.context, 20).toFloat()
        v.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        v.clipToOutline = true
    }

    /**
     * 关播放条内全部 TextView 跑马灯(v0.2.9:只关 MARQUEE/
     * isSelected 的不够,真机出现「ix) Wait」双份拼接)。
     * ellipsize END+单行+repeatLimit 0,原状态存档供还原。
     */
    private fun stopTitleMarquee(player: View) {
        var budget = 160
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > 7) return
            if (v is TextView && !v.text.isNullOrBlank()) {
                if (savedTextStates.none { it.first === v }) {
                    savedTextStates.add(Triple(v, v.ellipsize, v.isSelected))
                    savedMarqueeRepeat.add(v to v.marqueeRepeatLimit)
                }
                v.ellipsize = TextUtils.TruncateAt.END
                v.isSelected = false
                v.marqueeRepeatLimit = 0
                v.maxLines = 1
                v.setSingleLine(true)
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(player, 0)
        if (savedTextStates.isNotEmpty()) {
            KuLog.d(TAG, "播放条歌名跑马灯已关 ${savedTextStates.size} 处")
        }
    }

    /** 还原播放条/背景层边距、圆角裁剪与文字状态(v0.2.5 样式)。 */
    private fun restorePlayerStyle() {
        try {
            styledCover?.let { c ->
                coverOrigScale?.let { c.scaleX = it[0]; c.scaleY = it[1] }
                c.clipToOutline = false
            }
            styledPlayer?.let { v ->
                v.background = playerOrigBg
                v.clipToOutline = false
                v.outlineProvider = ViewOutlineProvider.BACKGROUND
                v.elevation = playerOrigElevation
                restoreMargins(v, playerOrigMargins)
            }
            styledBg?.let { v ->
                v.clipToOutline = false
                v.outlineProvider = ViewOutlineProvider.BACKGROUND
                restoreMargins(v, bgOrigMargins)
            }
            styledInnerBgs.forEach { (v, bg) -> v.background = bg }
            styledInnerBgs.clear()
            savedTextStates.forEach { (tv, ellipsize, selected) ->
                tv.ellipsize = ellipsize
                tv.isSelected = selected
            }
            savedMarqueeRepeat.forEach { (tv, limit) -> tv.marqueeRepeatLimit = limit }
            hiddenDupTitles.forEach { it.visibility = View.VISIBLE }
            savedTitleMargins.forEach { (tv, origMargin, origPadding) ->
                if (origMargin >= 0) {
                    (tv.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                        lp.leftMargin = origMargin
                        tv.layoutParams = lp
                    }
                }
                tv.setPadding(
                    origPadding, tv.paddingTop, tv.paddingRight, tv.paddingBottom
                )
            }
            avatarAnimView?.let { anim ->
                avatarOrigTranslation?.let {
                    anim.translationX = it[0]
                    anim.translationY = it[1]
                }
            }
        } catch (t: Throwable) {
            KuLog.e(TAG, "还原播放条样式异常", t)
        }
        styledPlayer = null
        styledBg = null
        playerOrigMargins = null
        bgOrigMargins = null
        savedTextStates.clear()
        savedMarqueeRepeat.clear()
        hiddenDupTitles.clear()
        savedTitleMargins.clear()
        titleFixedFor = null
        avatarAnimView = null
        avatarOrigTranslation = null
    }

    private fun restoreMargins(v: View, orig: IntArray?) {
        if (orig == null) return
        (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.leftMargin = orig[0]
            lp.topMargin = orig[1]
            lp.rightMargin = orig[2]
            lp.bottomMargin = orig[3]
            v.layoutParams = lp
        }
    }

    // ---------- 液态玻璃背景采样 ----------

    /**
     * 周期采样:胶囊挂载期间每 CAPTURE_INTERVAL_MS 刷新一次后方
     * 内容(滚动后玻璃不至于一直是旧画面)。有界:单任务链、
     * 胶囊卸载即停、采样连续太慢自适应停用周期部分。
     */
    private fun schedulePeriodicCapture(root: ViewGroup) {
        scheduleFrameLoop(root)
    }

    private fun scheduleHighlightLoop(root: ViewGroup) {
        scheduleFrameLoop(root)
    }

    /**
     * v0.3.4 实时背景:Choreographer 每 vsync 在绘制前采样胶囊
     * 后方一小块(复用 bitmap/canvas,clip 限光栅范围),滚动时
     * 玻璃背景跟手不滞后。采样耗时 EMA 自适应:>7ms 隔帧,
     * >14ms 隔 3 帧,避免拖垮宿主帧率。二级页只低频查栈顶。
     */
    private fun scheduleFrameLoop(root: ViewGroup) {
        synchronized(this) {
            if (frameLoopOn) return
            frameLoopOn = true
        }
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val cap = capsule
                if (cap == null || attachedRoot !== root) {
                    synchronized(this@GlassDock) { frameLoopOn = false }
                    return
                }
                frameCount++
                if (!mainPageVisible || !cap.isShown) {
                    if (frameCount % 30 == 0) checkMainPage(root)
                } else if (SystemClock.uptimeMillis() - lastVisibilityChangeMs < 380) {
                    // 页面过渡动画期间停采,别跟宿主抢帧
                } else if (frameCount % (2 + frameSkip) == 0) {
                    captureBackdrop(root)
                    glassDrawable?.invalidateSelf()
                    pillDrawable?.invalidateSelf()
                    cap.invalidate()
                }
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        Choreographer.getInstance().postFrameCallback(cb)
    }

    /**
     * 采样胶囊后方内容:临时隐藏胶囊,把 root 按 1/2 降采样画进
     * bitmap(只取胶囊区域并 clip 光栅范围),喂给
     * LiquidGlassDrawable:中心通透清晰,边缘带 shader 折射。
     * 失败/异常只降级为无采样玻璃渐变,不影响使用。
     * 耗时自适应:连续两次超 CAPTURE_SLOW_MS 就停周期采样。
     */
    private fun captureBackdrop(root: ViewGroup) {
        val cap = capsule ?: return
        val glass = glassDrawable ?: return
        if (!cap.isShown || cap.width <= 0 || cap.height <= 0) return
        if (root.width <= 0 || root.height <= 0) return
        // v0.3.1 关键:截整窗 rootView,不是 AdditionalLayout。
        // 胶囊后方在 AdditionalLayout 里是透明黑,截它必黑坨;
        // 整窗才有页面真实内容供中心通透+边缘折射。
        val source = (cap.rootView as? ViewGroup) ?: root
        val startMs = System.currentTimeMillis()
        try {
            val bw = (cap.width / CAPTURE_DOWNSCALE).coerceAtLeast(1)
            // v0.3.8 采样窗口上移:胶囊在流内,正后方是纯色底,
            // 折射纯色=没有玻璃感。上移播放条+胶囊高截列表
            // 滚动内容当 backdrop(像悬浮在内容上),shader 只
            // 采样 bitmap 上半区(offsetY=0),下半区留给边缘
            // 折射向下取样。shift 按播放条实高算,夹在窗内。
            val capLoc0 = capLocArr; cap.getLocationInWindow(capLoc0)
            val rootLoc0 = rootLocArr; source.getLocationInWindow(rootLoc0)
            val playerH = playerView?.height?.takeIf { it > 0 }
                ?: dp(cap.context, 65)
            val shiftPx = (cap.height + playerH + dp(cap.context, 8))
                .coerceAtMost((capLoc0[1] - rootLoc0[1]).coerceAtLeast(0))
            val bh = ((cap.height + shiftPx) / CAPTURE_DOWNSCALE)
                .coerceAtLeast(1)
            var bmp = reuseBmp
            if (bmp == null || bmp.isRecycled || bmp.width != bw || bmp.height != bh) {
                bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                reuseBmp = bmp
                reuseCanvas = Canvas(bmp)
            }
            val canvas = reuseCanvas!!
            canvas.save()
            val scale = 1f / CAPTURE_DOWNSCALE
            // v0.3.0 胶囊嵌在父 LinearLayout 里,left/top 是相对
            // 父容器的;采样要 root 坐标系偏移,用窗口坐标差算,
            // 嵌套多深都对(悬浮回退时与旧 cap.left/top 等价)。
            val offX = capLoc0[0] - rootLoc0[0]
            val offY = capLoc0[1] - rootLoc0[1] - shiftPx
            canvas.scale(scale, scale)
            canvas.translate(-offX.toFloat(), -offY.toFloat())
            // clip 必须用 root 坐标系的胶囊矩形(v0.2.9 根因修复):
            // 旧版 clipRect(0,0,宽,高) 在 scale+translate 后被变换
            // 到画布外,采样图基本为空,胶囊才又灰又不透明
            canvas.clipRect(
                offX.toFloat(), offY.toFloat(),
                (offX + cap.width).toFloat(),
                (offY + cap.height + shiftPx).toFloat()
            )
            // v0.3.6 用 alpha 藏胶囊采样:setVisibility 每帧触发
            // invalidate+requestLayout,是滚动/返回卡顿主因
            val prevAlpha = cap.alpha
            cap.alpha = 0f
            try {
                source.draw(canvas)
            } finally {
                cap.alpha = prevAlpha
                canvas.restore()
            }
            // v0.3.9 五层之一:低清采样两遍可分离盒模糊预柔化。
            // 模糊半径按 EMA 降级(卡就减半径,保帧率优先)。
            val blurred = blurBackdrop(bmp, cap.context)
            val old = lastBackdrop
            lastBackdrop = bmp
            captureSeq++
            if (captureSeq % 30 == 1 || old !== bmp) {
                glass.setBackdrop(bmp, 0, 0, blurred)
            } else {
                glass.setBackdrop(bmp, 0, 0, blurred)
            }
            // 选中药丸共用采样:偏移为药丸在胶囊内的位置
            pillDrawable?.let { pill ->
                pill.setBackdrop(bmp, cap.pillLeftPx(), cap.pillTopPx(), blurred)
            }
            if (captureSeq % 30 == 1) {
                // 亮度/环境色只算上半区(真正当 backdrop 的列表
                // 内容),整图含播放条会把对比度算歪
                val stats = backdropStats(bmp, cap.height / CAPTURE_DOWNSCALE)
                glass.setEnv(stats[0], stats[1], stats[2], stats[3])
                pillDrawable?.setEnv(stats[0], stats[1], stats[2], stats[3])
                applyTextContrast()
            }
            if (old != null && old !== bmp && old !== reuseBmp && !old.isRecycled) old.recycle()
            if (loggedGlassMode.compareAndSet(false, true)) {
                val centerPx = bmp.getPixel(
                    bmp.width / 2,
                    (cap.height / CAPTURE_DOWNSCALE / 2).coerceIn(0, bmp.height - 1)
                )
                val stats = backdropStats(bmp, cap.height / CAPTURE_DOWNSCALE)
                KuLog.i(
                    TAG,
                    "玻璃模式=${if (glass.isShaderActive()) "AGSL" else "降级渐变"} " +
                        "采样=${bmp.width}x${bmp.height} " +
                        "中心像素argb=${Color.alpha(centerPx)}," +
                        "${Color.red(centerPx)},${Color.green(centerPx)}," +
                        "${Color.blue(centerPx)} bgAlpha=${bgView?.alpha} " +
                        "胶囊=${cap.width}x${cap.height}px " +
                        "backdrop上移=${shiftPx}px 亮度=${stats[3]} " +
                        "方差=${stats[4]}" +
                        if (stats[4] < 0.002f) " 警告:采样近纯色/空" else ""
                )
            }
        } catch (t: Throwable) {
            KuLog.d(TAG, "玻璃背景采样失败,降级渐变玻璃: ${t.javaClass.simpleName}")
            return
        }
        val cost = (System.currentTimeMillis() - startMs).toFloat()
        captureCostEma = if (captureCostEma == 0f) cost
            else captureCostEma * 0.9f + cost * 0.1f
        val newSkip = when {
            captureCostEma > 10f -> 3
            captureCostEma > 5f -> 1
            else -> 0
        }
        if (newSkip != frameSkip) {
            frameSkip = newSkip
            KuLog.i(TAG, "实时采样耗时EMA=${captureCostEma}ms,隔帧=$frameSkip")
        }
    }

    /**
     * v0.3.9 预模糊:对降采样图做两遍可分离盒模糊(横+纵 x2,
     * 近似高斯)。blur=6(调试台定参)换算到采样图半径,EMA
     * 超阈自动减半径。像素数组复用,零每帧分配。失败返回原图。
     */
    private fun blurBackdrop(src: Bitmap, ctx: Context): Bitmap {
        return try {
            val w = src.width; val h = src.height
            var dst = blurBmp
            if (dst == null || dst.isRecycled || dst.width != w || dst.height != h) {
                dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                blurBmp = dst
            }
            val n = w * h
            var px = blurPixels
            if (px == null || px.size < n) { px = IntArray(n); blurPixels = px }
            var tmp = blurTmp
            if (tmp == null || tmp.size < n) { tmp = IntArray(n); blurTmp = tmp }
            src.getPixels(px, 0, w, 0, 0, w, h)
            val density = ctx.resources.displayMetrics.density
            var radius = (6f * density / CAPTURE_DOWNSCALE * 0.5f).toInt()
            if (captureCostEma > 10f) radius = (radius / 2).coerceAtLeast(1)
            else if (captureCostEma > 5f) radius = (radius * 3 / 4).coerceAtLeast(1)
            radius = radius.coerceIn(1, 8)
            repeat(2) {
                boxBlurPass(px, tmp, w, h, radius, horizontal = true)
                boxBlurPass(tmp, px, w, h, radius, horizontal = false)
            }
            dst.setPixels(px, 0, w, 0, 0, w, h)
            dst
        } catch (t: Throwable) {
            src
        }
    }

    /** 一遍盒模糊(滑动窗口求和,O(n) 与半径无关)。 */
    private fun boxBlurPass(
        src: IntArray, dst: IntArray, w: Int, h: Int,
        radius: Int, horizontal: Boolean
    ) {
        val win = radius * 2 + 1
        if (horizontal) {
            for (y in 0 until h) {
                val row = y * w
                var sr = 0; var sg = 0; var sb = 0; var sa = 0
                for (i in -radius..radius) {
                    val c = src[row + i.coerceIn(0, w - 1)]
                    sa += c ushr 24; sr += (c shr 16) and 0xFF
                    sg += (c shr 8) and 0xFF; sb += c and 0xFF
                }
                for (x in 0 until w) {
                    dst[row + x] = (sa / win shl 24) or (sr / win shl 16) or
                        (sg / win shl 8) or (sb / win)
                    val outC = src[row + (x - radius).coerceIn(0, w - 1)]
                    val inC = src[row + (x + radius + 1).coerceIn(0, w - 1)]
                    sa += (inC ushr 24) - (outC ushr 24)
                    sr += ((inC shr 16) and 0xFF) - ((outC shr 16) and 0xFF)
                    sg += ((inC shr 8) and 0xFF) - ((outC shr 8) and 0xFF)
                    sb += (inC and 0xFF) - (outC and 0xFF)
                }
            }
        } else {
            for (x in 0 until w) {
                var sr = 0; var sg = 0; var sb = 0; var sa = 0
                for (i in -radius..radius) {
                    val c = src[i.coerceIn(0, h - 1) * w + x]
                    sa += c ushr 24; sr += (c shr 16) and 0xFF
                    sg += (c shr 8) and 0xFF; sb += c and 0xFF
                }
                for (y in 0 until h) {
                    dst[y * w + x] = (sa / win shl 24) or (sr / win shl 16) or
                        (sg / win shl 8) or (sb / win)
                    val outC = src[(y - radius).coerceIn(0, h - 1) * w + x]
                    val inC = src[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                    sa += (inC ushr 24) - (outC ushr 24)
                    sr += ((inC shr 16) and 0xFF) - ((outC shr 16) and 0xFF)
                    sg += ((inC shr 8) and 0xFF) - ((outC shr 8) and 0xFF)
                    sb += (inC and 0xFF) - (outC and 0xFF)
                }
            }
        }
    }

    /** backdrop 上半区统计:[envR,envG,envB,亮度,亮度方差]。
     *  方差近零=采样到纯色/空图,玻璃必然没折射感,日志报警。 */
    private fun backdropStats(bmp: Bitmap, topRows: Int): FloatArray {
        var sum = 0.0; var sum2 = 0.0
        var sr = 0L; var sg = 0L; var sb = 0L; var n = 0
        val rows = topRows.coerceIn(1, bmp.height)
        var y = 0
        while (y < rows) {
            var x = 0
            while (x < bmp.width) {
                val px = bmp.getPixel(x, y)
                val r = Color.red(px); val g = Color.green(px)
                val b = Color.blue(px)
                val lum = (r * 299 + g * 587 + b * 114) / 1000.0 / 255.0
                sum += lum; sum2 += lum * lum
                sr += r; sg += g; sb += b; n++
                x += 4
            }
            y += 4
        }
        if (n == 0) return floatArrayOf(0.94f, 0.96f, 0.98f, 0.5f, 0f)
        val mean = sum / n
        return floatArrayOf(
            (sr / n).toFloat() / 255f, (sg / n).toFloat() / 255f,
            (sb / n).toFloat() / 255f, mean.toFloat(),
            (sum2 / n - mean * mean).toFloat().coerceAtLeast(0f)
        )
    }

    /**
     * 给播放条和根挂 layout 监听:播放条出现/隐藏/变高、根尺寸
     * 变化时校准胶囊锚点。监听只挂在两个具体 view 上,次数有界,
     * 不是 hook,不影响其它 view。restore 时摘除。
     */
    private fun attachLayoutListeners(root: ViewGroup) {
        var listener = layoutListener
        if (listener == null) {
            listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (capsule != null && attachedRoot === root) {
                    enforceHidden()
                    reposition(root)
                }
            }
            layoutListener = listener
            root.addOnLayoutChangeListener(listener)
        }
        // 播放条可能晚于挂载才找到,找到后补挂监听(只挂一次)
        val player = playerView
        if (player != null && listenerPlayer !== player) {
            listenerPlayer?.removeOnLayoutChangeListener(listener)
            player.addOnLayoutChangeListener(listener)
            listenerPlayer = player
        }
    }

    // ---------- 底栏识别(与 v0.2.1 一致) ----------

    /**
     * 识别底栏容器,优先级:
     * 1. setMainBottomBarRoot 的参数(宿主亲手给的);
     * 2. AdditionalLayout.getMainBottomBarView() 直达;
     * 3. 有界兜底扫描(深度/节点上限内找含 BottomTabItemView 直接子级、
     *    且不含迷你播放条的容器)。
     * 候选必须通过校验:不是播放条、子树(有界)内含 tab item。
     */
    private fun identifyBottomBar(root: ViewGroup, barHint: View?): View? {
        val player = HookUtil.call(root, "getPlayingBarView") as? View
        val candidates = listOfNotNull(
            barHint,
            HookUtil.call(root, "getMainBottomBarView") as? View
        )
        for (c in candidates) {
            // 必须真在 root 树内:藏一个未上树的副本等于没藏(v0.2.1 真机)
            if (c !== root && c !== player && isDescendantOf(c, root) && isBottomBar(c)) return c
        }
        return scanForBottomBar(root, player)
    }

    private fun isDescendantOf(v: View, root: ViewGroup): Boolean {
        var p = v.parent as? View
        while (p != null) {
            if (p === root) return true
            p = p.parent as? View
        }
        return false
    }

    /** 候选校验:自身不是播放条,且有界子树内含 BottomTabItemView。 */
    private fun isBottomBar(v: View): Boolean {
        if (v.javaClass.name.contains("CompactPlayingBarView")) return false
        if (v.javaClass.name.endsWith("BottomTabItemView")) return false
        return containsTabItem(v, 0, intArrayOf(MAX_SCAN_NODES))
    }

    /** 有界查找:深度和节点预算双上限,单次调用最多访问 MAX_SCAN_NODES 个节点。 */
    private fun containsTabItem(v: View, depth: Int, budget: IntArray): Boolean {
        if (budget[0]-- <= 0 || depth > MAX_SCAN_DEPTH) return false
        if (v.javaClass.name.endsWith("BottomTabItemView")) return true
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                if (containsTabItem(v.getChildAt(i), depth + 1, budget)) return true
            }
        }
        return false
    }

    /** 兜底扫描:单遍有界遍历,不做每节点子树重扫(旧版 O(n²) 是卡死元凶之一)。 */
    private fun scanForBottomBar(root: ViewGroup, player: View?): View? {
        var best: View? = null
        var bestDepth = -1
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            if (v !is ViewGroup || v === player) return
            if (v.javaClass.name.contains("CompactPlayingBarView")) return
            if (v !== root && depth > bestDepth) {
                val directTab = (0 until v.childCount).any {
                    v.getChildAt(it).javaClass.name.endsWith("BottomTabItemView")
                }
                if (directTab) {
                    best = v
                    bestDepth = depth
                }
            }
            for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(root, 0)
        return best
    }

    private fun collectTabItems(bar: View): List<View> {
        val out = mutableListOf<View>()
        var budget = MAX_SCAN_NODES
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            if (v.javaClass.name.endsWith("BottomTabItemView")) {
                out.add(v)
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(bar, 0)
        return out.filter { it.visibility == View.VISIBLE || hiddenViews.contains(it) }
    }

    // ---------- 胶囊构建 / 内建隐藏过滤 ----------

    /**
     * 该条目是否被隐藏开关命中:类名直达(VipTab/ShortPlay 的
     * BottomTabItemView 子类)+ 文案兜底,与 BottomTabHook 同一份
     * 开关。内建在胶囊构建里,不依赖配置层过滤的时序。
     */
    private fun isHiddenTab(item: View, label: String?): Boolean {
        val name = item.javaClass.name
        if (Prefs.get(Prefs.KEY_HIDE_VIP_TAB) &&
            (name.contains("VipTabBottomTabItemView") ||
                (label != null && label.contains("会员")))
        ) return true
        if (Prefs.get(Prefs.KEY_HIDE_SHORTPLAY_TAB) &&
            (name.contains("ShortPlayBottomTabItemView") ||
                label == "视频" || (label != null && label.contains("短剧")))
        ) return true
        return false
    }

    /** 过滤后的胶囊条目:(原条目 view, 文案, 原下标)。 */
    private fun filteredItems(bar: View): List<Triple<View, String, Int>> {
        return collectTabItems(bar).mapIndexedNotNull { index, item ->
            val label = findLabel(item)
            if (isHiddenTab(item, label)) {
                KuLog.d(TAG, "胶囊过滤隐藏条目 ${item.javaClass.simpleName} label=$label")
                null
            } else {
                Triple(item, label ?: "Tab${index + 1}", index)
            }
        }
    }

    private fun buildCapsule(ctx: Context): CapsuleLayout {
        val glass = LiquidGlassDrawable(ctx.resources.displayMetrics.density)
        glassDrawable = glass
        val cap = CapsuleLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            tag = CAPSULE_TAG
            val padH = dp(ctx, 8)
            val padV = dp(ctx, CAPSULE_PAD_V_DP)
            setPadding(padH, padV, padH, padV)
            // 液态玻璃自绘:背景采样模糊+透光+镜面高光+边缘亮边
            background = glass
            elevation = dp(ctx, 10).toFloat()
            clipChildren = false
            clipToPadding = false
            clipToOutline = false
            // 圆角 outline 让投影贴合胶囊形状,白底上轮廓清晰
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(
                        0, 0, view.width, view.height, view.height / 2f
                    )
                }
            }
        }
        return cap
    }


    /**
     * 胶囊容器(v0.3.1):选中药丸不是某个 TextView 的背景,而是
     * 画在文字下层的一块可动玻璃。切 tab 时药丸带弹簧过冲滑
     * 过去,途中横向拉伸、纵向 squash(Duang 感),落定回弹。
     */
    class CapsuleLayout(ctx: Context) : LinearLayout(ctx) {
        var pillDrawable: LiquidGlassDrawable? = null
        private var pillLeft = 0f
        private var pillTop = 0f
        private var pillW = 0f
        private var pillH = 0f
        private var pillScaleY = 1f
        private var animator: ValueAnimator? = null
        var pillTargetPos: Int = -1
        /** 拖动松手选中回调(GlassDock 接:转发原条目点击)。 */
        var onDragSelect: ((Int) -> Unit)? = null
        /** 药丸中心+press 连续回调:染色按覆盖度插值,不跳变。 */
        var onPillProgress: ((Float, Float) -> Unit)? = null
        private var downX = 0f
        private var downY = 0f
        private var dragging = false
        /** tab 位置 -> 子 view 下标(中间 + 钮占一个子位)。 */
        var tabIndices: List<Int> = emptyList()
        fun tabChildIndex(pos: Int): Int =
            tabIndices.getOrElse(pos) { pos }
        private var pillMagnify = 1f
        private var pillMagnifyX = 1f
        private var pressCur = 0f
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        // Kyant DampedDragAnimation springs (Compose spring()):
        // value dampingRatio=1 stiffness=1000 (critically damped,
        // no wobble), scale damping 0.6/0.7 stiffness=250,
        // pressProgress damping=1 stiffness=1000.
        private var springCenter = 0f
        private var springVel = 0f
        private var springTarget = 0f
        private var springActive = false
        private var press = 0f
        private var pressVel = 0f
        private var pressTarget = 0f
        private var scaleCur = 1f
        private var scaleVel = 0f
        private var lastFrameNs = 0L
        private val frameCb = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNs: Long) {
                if (!springActive) return
                val dt = if (lastFrameNs == 0L) 1f / 60f else
                    ((frameTimeNs - lastFrameNs) / 1e9f).coerceIn(0.001f, 0.05f)
                lastFrameNs = frameTimeNs
                // semi-implicit Euler, substep for stiffness 1000
                var remain = dt
                while (remain > 0f) {
                    val h = minOf(remain, 1f / 240f); remain -= h
                    // v0.3.9 调试台定参:拖动跟手刚度300(近临界),
                    // 松手回位刚度185 ζ0.68(轻过冲 Duang),
                    // 按压刚度300
                    val k = if (dragging) 300f else 185f
                    val zeta = if (dragging) 0.95f else 0.68f
                    val acc = -k * (springCenter - springTarget) -
                        2f * zeta * kotlin.math.sqrt(k) * springVel
                    springVel += acc * h; springCenter += springVel * h
                    val pAcc = -300f * (press - pressTarget) -
                        2f * 0.9f * 17.32f * pressVel
                    pressVel += pAcc * h; press += pressVel * h
                    scaleCur = press.coerceIn(0f, 1f)
                }
                // 按压形变定参:横1.11 纵1.33(纵向长高突出框外,
                // 横向只放大一点,不膨胀成椭圆)
                pressCur = press.coerceIn(0f, 1f)
                pillMagnifyX = 1f + 0.11f * pressCur
                pillMagnify = 1f + 0.33f * pressCur
                // velocity stretch (Kyant layerBlock, capped small)
                val vNorm = (springVel / 3000f).coerceIn(-0.15f, 0.15f)
                val baseW = pillBaseW()
                if (baseW > 0f) {
                    pillW = baseW / (1f - vNorm * 0.75f)
                    pillScaleY = 1f - vNorm * 0.25f
                }
                pillLeft = springCenter - pillW / 2f
                pillDrawable?.pressProgress = press.coerceIn(0f, 1f)
                pillDrawable?.setBackdropOffset(pillLeftPx(), pillTopPx())
                onPillProgress?.invoke(springCenter, pressCur)
                invalidate()
                val settled = kotlin.math.abs(springCenter - springTarget) < 0.5f &&
                    kotlin.math.abs(springVel) < 8f &&
                    kotlin.math.abs(press - pressTarget) < 0.01f
                if (settled && !dragging) {
                    springActive = false; lastFrameNs = 0L
                    pillLeft = springTarget - pillW / 2f
                    invalidate()
                } else {
                    android.view.Choreographer.getInstance().postFrameCallback(this)
                }
            }
        }
        private fun pillBaseW(): Float {
            val n = if (tabIndices.isEmpty()) childCount else tabIndices.size
            if (n == 0 || pillTargetPos < 0) return pillW
            return getChildAt(tabChildIndex(pillTargetPos.coerceIn(0, n - 1)))
                .width.toFloat()
        }
        private fun startSpring() {
            if (!springActive) {
                springActive = true; lastFrameNs = 0L
                android.view.Choreographer.getInstance().postFrameCallback(frameCb)
            }
        }
        private var lastDragX = 0f
        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop

        private fun childCenter(i: Int): Float {
            val c = getChildAt(tabChildIndex(i))
            return c.left + c.width / 2f
        }
        private fun nearestPos(centerX: Float): Int {
            val n = if (tabIndices.isEmpty()) childCount else tabIndices.size
            var best = 0; var bd = Float.MAX_VALUE
            for (i in 0 until n) {
                val d = kotlin.math.abs(childCenter(i) - centerX)
                if (d < bd) { bd = d; best = i }
            }
            return best
        }
        /** 药丸中心跟手指,夹在首末条目中心之间,速度拉伸。 */
        private fun dragPillTo(centerX: Float, velocity: Float) {
            if (childCount == 0) return
            val n = if (tabIndices.isEmpty()) childCount else tabIndices.size
            val first = childCenter(0)
            val last = childCenter(n - 1)
            springTarget = centerX.coerceIn(minOf(first, last), maxOf(first, last))
            pressTarget = 1f
            startSpring()
        }

        /** 按住即 pop:药丸跳到手指下放大突出框外(微信水滴)。
         *  点在中间 + 钮上不 pop。只设弹簧目标,不拦截点击。 */
        private fun pressDown(x: Float) {
            if (childCount == 0) return
            val n = if (tabIndices.isEmpty()) childCount else tabIndices.size
            if (n == 0) return
            // + 钮是 tabIndices 之外的子 view,命中它不 pop
            for (i in 0 until childCount) {
                if (tabIndices.contains(i)) continue
                val c = getChildAt(i)
                if (x >= c.left && x <= c.right) return
            }
            val first = childCenter(0)
            val last = childCenter(n - 1)
            if (springCenter == 0f) springCenter = pillLeft + pillW / 2f
            springTarget = x.coerceIn(minOf(first, last), maxOf(first, last))
            pressTarget = 1f
            startSpring()
        }

        private fun pressRelease() {
            if (!dragging) {
                pressTarget = 0f
                // 落回当前选中条目中心,别停在手指位置
                if (pillTargetPos >= 0 &&
                    tabChildIndex(pillTargetPos) in 0 until childCount) {
                    springTarget = childCenter(pillTargetPos)
                }
                startSpring()
            }
        }

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; lastDragX = e.x
                    dragging = false
                    pressDown(e.x)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) pressRelease()
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging &&
                        kotlin.math.abs(e.x - downX) > touchSlop &&
                        kotlin.math.abs(e.x - downX) >
                            kotlin.math.abs(e.y - downY)) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
            }
            return dragging
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y; lastDragX = e.x
                    pressDown(e.x)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging &&
                        kotlin.math.abs(e.x - downX) > touchSlop) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        dragPillTo(e.x, e.x - lastDragX)
                        lastDragX = e.x
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        val pos = nearestPos(e.x)
                        // 松手吸附到最近条目并确认选中(切 tab);
                        // shrink 由 movePillTo 的延迟 press 释放走
                        // 弹簧,别在回调里 animate=false 瞬间重置
                        movePillTo(pos, animate = true)
                        onDragSelect?.invoke(pos)
                    } else {
                        pressRelease()
                    }
                    return true
                }
            }
            return super.onTouchEvent(e)
        }

        fun pillLeftPx(): Int = pillLeft.toInt()
        fun pillTopPx(): Int = pillTop.toInt()

        fun movePillTo(pos: Int, animate: Boolean) {
            pillTargetPos = pos
            if (pos < 0 || tabChildIndex(pos) >= childCount) return
            val child = getChildAt(tabChildIndex(pos))
            if (child.width <= 0) {
                post { movePillTo(pos, false) }
                return
            }
            val tL = child.left.toFloat()
            val tT = child.top.toFloat()
            val tW = child.width.toFloat()
            val tH = child.height.toFloat()
            if (!animate || pillW <= 0f) {
                pillMagnify = 1f; pillMagnifyX = 1f
                animator?.cancel()
                springActive = false; springVel = 0f
                press = 0f; pressTarget = 0f; scaleCur = 1f
                springCenter = tL + tW / 2f; springTarget = springCenter
                pillLeft = tL; pillTop = tT; pillW = tW; pillH = tH
                pillScaleY = 1f
                pressCur = 0f
                pillDrawable?.pressProgress = 0f
                pillDrawable?.setBackdropOffset(pillLeftPx(), pillTopPx())
                onPillProgress?.invoke(springCenter, 0f)
                invalidate()
                return
            }
            // Kyant animateToValue: press, spring to target,
            // release press when settled (frameCb pressTarget
            // flips via postDelayed-free settle check below)
            if (springCenter == 0f) springCenter = pillLeft + pillW / 2f
            springTarget = tL + tW / 2f
            pillTop = tT; pillH = tH
            pressTarget = 1f
            startSpring()
            // release press after value mostly arrives
            postDelayed({
                if (!dragging) { pressTarget = 0f; startSpring() }
            }, 180)
        }

        override fun onLayout(
            changed: Boolean, l: Int, t: Int, r: Int, b: Int
        ) {
            super.onLayout(changed, l, t, r, b)
            // 尺寸变化且没在滑动:药丸贴回目标条目
            if (!dragging && animator?.isRunning != true &&
                tabChildIndex(pillTargetPos) in 0 until childCount) {
                val child = getChildAt(tabChildIndex(pillTargetPos))
                if (child.width > 0) {
                    pillLeft = child.left.toFloat()
                    pillTop = child.top.toFloat()
                    pillW = child.width.toFloat()
                    pillH = child.height.toFloat()
                }
            }
        }

        override fun dispatchDraw(canvas: Canvas) {
            val pill = pillDrawable
            if (pill != null && pillW > 0f && pillH > 0f) {
                val density = resources.displayMetrics.density
                // 按住上浮:水滴浮出框外,不是在框里放大
                val floatY = -density * 3f * pressCur
                if (pressCur > 0.01f) {
                    shadowPaint.color = Color.argb(
                        (70 * pressCur).toInt(), 10, 14, 24
                    )
                    val sw = pillW * pillMagnifyX
                    val sh = pillH * pillScaleY * pillMagnify
                    val cx = pillLeft + pillW / 2f
                    val cyS = pillTop + pillH / 2f + floatY + density * 7f
                    val sr = minOf(density * 28f, sh / 2f)
                    canvas.drawRoundRect(
                        cx - sw / 2f, cyS - sh / 2f,
                        cx + sw / 2f, cyS + sh / 2f,
                        sr, sr, shadowPaint
                    )
                }
                canvas.save()
                canvas.translate(0f, floatY)
                val cy = pillTop + pillH / 2f
                canvas.scale(
                    pillMagnifyX, pillScaleY * pillMagnify,
                    pillLeft + pillW / 2f, cy
                )
                pill.setBounds(
                    pillLeft.toInt(), pillTop.toInt(),
                    (pillLeft + pillW).toInt(), (pillTop + pillH).toInt()
                )
                pill.draw(canvas)
                canvas.restore()
            }
            super.dispatchDraw(canvas)
        }

        override fun onDetachedFromWindow() {
            animator?.cancel(); springActive = false
            super.onDetachedFromWindow()
        }
    }

    /**
     * iOS Liquid Glass 观感自绘 drawable:
     * - 底层:后方内容采样 bitmap 放大绘制(降采样即模糊),
     *   叠高饱和+微亮 ColorMatrix,透光不发灰;
     * - 中层:白色透光渐变(上亮下透)+ 顶部镜面高光带;
     * - 边缘:一圈亮描边 + 内侧细高光,模拟玻璃折射边;
     * - 底部:淡淡内阴影,给厚度感。
     * 无采样时降级为半透明玻璃渐变,观感仍在。
     */
    class LiquidGlassDrawable(
        private val density: Float,
        private val isPill: Boolean = false
    ) : Drawable() {

        @Volatile private var backdrop: Bitmap? = null
        @Volatile private var backdropBlur: Bitmap? = null
        /** 顶部宽高光横向位置 0..1,随药丸/拖动走。 */
        @Volatile var specPos = 0.5f
        private var cachedBmpShader: BitmapShader? = null
        private var cachedBmpFor: Bitmap? = null
        private var cachedBlurShader: BitmapShader? = null
        private var cachedBlurFor: Bitmap? = null
        private val innerRect = RectF()
        /** 本 drawable 在采样区域(胶囊)内的偏移(px),药丸用。 */
        @Volatile private var backdropOffsetX = 0
        @Volatile private var backdropOffsetY = 0
        private val path = Path()
        private val rect = RectF()
        private val clipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            isFilterBitmap = true
            colorFilter = ColorMatrixColorFilter(
                ColorMatrix().apply { setSaturation(1.72f) }
            )
        }
        private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val specularPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        /**
         * AGSL 液态玻璃 shader(v0.2.6,API 33+):边缘透镜折射 +
         * 色散 + 镜面高光 + 边缘亮边。编译失败置 null 降级渐变配方。
         * backdrop 输入为采样 bitmap 的 BitmapShader,坐标经
         * localMatrix 映射回采样图;uniform size/origin 为本
         * drawable 在画布上的尺寸与原点,offset 为在采样区内偏移。
         */
        private var runtimeShader: RuntimeShader? = null
        private var shaderFailed = false

        /** 背景亮度 0..1:文字对比度自适应+shader 用。 */
        @Volatile var bendScale = 1f
        /** Kyant pressProgress:0 idle,1 pressed/dragging. */
        @Volatile var pressProgress = 0f
        @Volatile var brightFactor = 0.5f
            private set
        /** 采样平均色(v0.2.8 环境色映射):表面极淡映射环境色。 */
        @Volatile private var envR = 0.94f
        @Volatile private var envG = 0.96f
        @Volatile private var envB = 0.98f

        fun isShaderActive(): Boolean =
            !shaderFailed && Build.VERSION.SDK_INT >= 33

        fun setBackdropOffset(offsetX: Int, offsetY: Int) {
            backdropOffsetX = offsetX
            backdropOffsetY = offsetY
            invalidateSelf()
        }

        /** 亮度/环境色由 GlassDock 按 backdrop 上半区算好喂入。 */
        fun setEnv(r: Float, g: Float, b: Float, bright: Float) {
            envR = r; envG = g; envB = b; brightFactor = bright
        }

        fun setBackdrop(
            bmp: Bitmap, offsetX: Int, offsetY: Int,
            blurred: Bitmap? = null
        ) {
            backdrop = bmp
            backdropBlur = blurred ?: bmp
            backdropOffsetX = offsetX
            backdropOffsetY = offsetY
            invalidateSelf()
        }

        private fun obtainShader(): RuntimeShader? {
            if (shaderFailed || Build.VERSION.SDK_INT < 33) return null
            runtimeShader?.let { return it }
            return try {
                RuntimeShader(AGSL_LIQUID_GLASS).also { runtimeShader = it }
            } catch (t: Throwable) {
                shaderFailed = true
                KuLog.w(TAG, "AGSL 液态玻璃编译失败,降级渐变玻璃: ${t.message}")
                null
            }
        }

        /**
         * shader 绘制:成功返回 true。采样坐标在 shader 内按
         * 圆角矩形 SDF 做边缘弯折,RGB 三通道沿径向错位色散。
         */
        private fun drawWithShader(canvas: Canvas, radius: Float): Boolean {
            val bmp = backdrop ?: return false
            if (bmp.isRecycled) return false
            val shader = obtainShader() ?: return false
            return try {
                // 采样图覆盖胶囊区域。v0.2.7:不用 BitmapShader
                // localMatrix(映射方向与预期相反会采样到边缘暗
                // 像素,真机胶囊整块发黑),坐标在 shader 内由
                // origin/offset/downscale 显式算:胶囊本体 offset=0,
                // 药丸 offset 为其在胶囊内位置
                // BitmapShader 缓存复用,draw 内零分配
                if (cachedBmpFor !== bmp || cachedBmpShader == null) {
                    cachedBmpShader = BitmapShader(
                        bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP
                    )
                    cachedBmpFor = bmp
                }
                val blurBmp = backdropBlur?.takeIf { !it.isRecycled } ?: bmp
                if (cachedBlurFor !== blurBmp || cachedBlurShader == null) {
                    cachedBlurShader = BitmapShader(
                        blurBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP
                    )
                    cachedBlurFor = blurBmp
                }
                shader.setInputShader("backdrop", cachedBmpShader!!)
                shader.setInputShader("backdropBlur", cachedBlurShader!!)
                shader.setFloatUniform("size", rect.width(), rect.height())
                shader.setFloatUniform("origin", rect.left, rect.top)
                shader.setFloatUniform(
                    "offset",
                    backdropOffsetX.toFloat(), backdropOffsetY.toFloat()
                )
                shader.setFloatUniform(
                    "downscale", CAPTURE_DOWNSCALE.toFloat()
                )
                shader.setFloatUniform("radius", radius)
                // 折射只在边缘带内(v0.2.8):带宽约 14dp,带内
                // 最大弯折约 10dp,中心零偏移保持通透清晰
                // Kyant LiquidBottomTabs: capsule lens(24dp,24dp);
                // pill lens(10dp,14dp) scaled by pressProgress
                // 调试台定参:折射18 药丸倍率1.15 斜面14 色散0.20
                val pp = pressProgress.coerceIn(0f, 1f)
                shader.setFloatUniform("bendPx",
                    density * (if (isPill) 18f * 1.15f * (0.55f + 0.45f * pp)
                        else 18f) * bendScale)
                shader.setFloatUniform("caPx",
                    density * (if (isPill) 1.0f * pp else 0.4f))
                shader.setFloatUniform("edgeBandPx",
                    density * (if (isPill) 14f * (0.8f + 0.4f * pp) else 14f))
                shader.setFloatUniform("specPos", specPos)
                shader.setFloatUniform("pillBoost", if (isPill) 1f else 0f)
                shader.setFloatUniform("press", pp)
                shader.setFloatUniform("bright", brightFactor)
                shader.setFloatUniform("envColor", envR, envG, envB)
                // 随动高光相位:秒,取模防 float 精度漂移
                shader.setFloatUniform(
                    "time",
                    (SystemClock.uptimeMillis() % 3_600_000L) / 1000f
                )
                shaderPaint.shader = shader
                canvas.drawPath(path, shaderPaint)
                true
            } catch (t: Throwable) {
                shaderFailed = true
                KuLog.w(TAG, "AGSL 液态玻璃绘制失败,降级渐变玻璃: ${t.javaClass.simpleName}")
                false
            }
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            val inset = density * 0.75f
            rect.set(
                b.left + inset, b.top + inset,
                b.right - inset, b.bottom - inset
            )
            val radius = if (isPill) minOf(density * 28f, rect.height() / 2f)
                else rect.height() / 2f
            path.reset()
            path.addRoundRect(rect, radius, radius, Path.Direction.CW)

            canvas.save()
            canvas.clipPath(path)
            if (drawWithShader(canvas, radius)) {
                canvas.restore()
                drawEdgeStroke(canvas, radius)
                return
            }
            // 降级配方:采样背景 1:1 透光(v0.2.8 中心通透清晰,
            // 不再放大模拟模糊)+极淡透光渐变+高光+内阴影
            val bmp = backdropBlur?.takeIf { !it.isRecycled } ?: backdrop
            if (bmp != null && !bmp.isRecycled) {
                // 药丸只取采样图中对应区域,胶囊取整图
                val src = android.graphics.Rect(
                    (backdropOffsetX / CAPTURE_DOWNSCALE).coerceIn(0, bmp.width - 1),
                    (backdropOffsetY / CAPTURE_DOWNSCALE).coerceIn(0, bmp.height - 1),
                    ((backdropOffsetX + rect.width().toInt()) / CAPTURE_DOWNSCALE)
                        .coerceIn(1, bmp.width),
                    ((backdropOffsetY + rect.height().toInt()) / CAPTURE_DOWNSCALE)
                        .coerceIn(1, bmp.height)
                )
                canvas.drawBitmap(bmp, src, rect, backdropPaint)
            } else {
                clipPaint.color = if (isPill) Color.argb(40, 255, 255, 255)
                    else Color.argb(110, 28, 32, 44)
                canvas.drawRect(rect, clipPaint)
            }
            // 透光渐变:上部更亮,下部更透
            tintPaint.shader = LinearGradient(
                rect.left, rect.top, rect.left, rect.bottom,
                Color.argb(if (isPill) 36 else 28, 255, 255, 255),
                Color.argb(if (isPill) 20 else 14, 255, 255, 255),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(rect, tintPaint)
            // 顶部镜面高光带
            // 移动高光:亮带随时间横向漂移(降级配方也有动效)
            val driftX = rect.left + rect.width() *
                (0.5f + 0.42f * kotlin.math.sin(
                    SystemClock.uptimeMillis() / 1400.0).toFloat())
            specularPaint.shader = LinearGradient(
                driftX - rect.width() * 0.45f, rect.top,
                driftX + rect.width() * 0.45f, rect.bottom,
                Color.argb(0, 255, 255, 255),
                Color.argb(110, 255, 255, 255),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(rect, specularPaint)
            // 底部内阴影
            shadowPaint.shader = LinearGradient(
                rect.left, rect.bottom - rect.height() * 0.45f,
                rect.left, rect.bottom,
                Color.argb(0, 30, 40, 60),
                Color.argb(36, 30, 40, 60),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(rect, shadowPaint)
            canvas.restore()
            drawEdgeStroke(canvas, radius)
        }

        /** 边缘描边:深色外圈(白底对比度)+ 亮描边 + 内侧细高光。 */
        private fun drawEdgeStroke(canvas: Canvas, radius: Float) {
            // 细深描边(v0.2.7):浅玻璃在白底靠它+投影区分,
            // 固定轻量 alpha,不随亮度加重成黑边
            strokePaint.strokeWidth = density * 1.0f
            strokePaint.shader = null
            strokePaint.color = Color.argb(if (brightFactor > 0.6f) 70 else 28, 20, 24, 36)
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
            strokePaint.strokeWidth = density * 1.1f
            strokePaint.shader = LinearGradient(
                rect.left, rect.top, rect.left, rect.bottom,
                Color.argb(150, 255, 255, 255),
                Color.argb(60, 255, 255, 255),
                Shader.TileMode.CLAMP
            )
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
            val inner = innerRect.apply {
                val i = density * 1.6f
                set(rect.left + i, rect.top + i, rect.right - i, rect.bottom - i)
            }
            strokePaint.strokeWidth = density * 0.6f
            strokePaint.shader = null
            strokePaint.color = Color.argb(65, 255, 255, 255)
            canvas.drawRoundRect(inner, radius, radius, strokePaint)
        }

        override fun setAlpha(alpha: Int) {
            // 固定透光配方,不响应外部 alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            // 不响应外部滤镜
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT

        companion object {
            /**
             * AGSL 液态玻璃(v0.2.8 设计规则):圆角矩形 SDF 算
             * 距边缘距离,中心区域零偏移零模糊高度通透,只在
             * 边缘带内采样向中心弯折(透镜折射)+轻微色散;
             * 白色高光随 time 沿轮廓缓慢漂移;极淡环境色映射;
             * 浅 tint+亮度下限防黑坨。
             */
            private const val AGSL_LIQUID_GLASS = """
                // Optics ported from Kyant0/AndroidLiquidGlass
                // (Apache-2.0) Backdrop lens shader: SDF-gradient
                // normal + circleMap height profile + 7-tap
                // dispersion. Adapted: no blur (clear centre per
                // spec), alpha/tint lowered so it is not frosted.
                uniform shader backdrop;
                uniform shader backdropBlur;
                uniform float2 size;
                uniform float2 origin;
                uniform float2 offset;
                uniform float downscale;
                uniform float radius;
                uniform float bendPx;
                uniform float caPx;
                uniform float edgeBandPx;
                uniform float bright;
                uniform float3 envColor;
                uniform float time;
                uniform float pillBoost;
                uniform float press;
                uniform float specPos;

                float sdRoundRect(float2 coord, float2 halfSize, float r) {
                    float2 q = abs(coord) - (halfSize - float2(r));
                    return length(max(q, float2(0.0)))
                        + min(max(q.x, q.y), 0.0) - r;
                }
                float2 gradSd(float2 coord, float2 halfSize, float r) {
                    float2 q = abs(coord) - (halfSize - float2(r));
                    if (q.x >= 0.0 || q.y >= 0.0) {
                        return sign(coord) * normalize(max(q, float2(0.0)));
                    }
                    float gx = step(q.y, q.x);
                    return sign(coord) * float2(gx, 1.0 - gx);
                }
                float circleMap(float x) {
                    return 1.0 - sqrt(max(1.0 - x * x, 0.0));
                }
                half3 sampleAt(float2 sp) {
                    float2 bp = (sp - origin + offset) / downscale;
                    return backdrop.eval(bp).rgb;
                }
                half3 sampleBlur(float2 sp) {
                    float2 bp = (sp - origin + offset) / downscale;
                    return backdropBlur.eval(bp).rgb;
                }

                half4 main(float2 fragCoord) {
                    float2 p = fragCoord - origin;
                    float2 halfSize = size * 0.5;
                    float2 centered = p - halfSize;
                    float sd = sdRoundRect(centered, halfSize, radius);
                    float distIn = max(-sd, 0.0);
                    float edge = 1.0 - smoothstep(0.0, edgeBandPx, distIn);
                    // Kyant: displacement = circleMap(1 - dist/height)
                    // * amount, sampled inward along SDF normal.
                    float t = clamp(distIn / max(edgeBandPx, 1.0), 0.0, 1.0);
                    // smoothstep 衰减防硬过渡;圆角大曲率处更强
                    float corner = pow(abs(centered.x * centered.y)
                        / max(halfSize.x * halfSize.y, 1.0), 0.7);
                    float fall = 1.0 - smoothstep(0.0, 1.0, t);
                    float d = circleMap(1.0 - t) * bendPx * fall
                        * (0.72 + 0.55 * corner);
                    float gradRadius = min(radius * 1.5,
                        min(halfSize.x, halfSize.y));
                    float2 grad = gradSd(centered, halfSize, gradRadius);
                    float2 sp = fragCoord - d * grad;
                    half3 col;
                    if (caPx > 0.01) {
                        // Kyant 7-tap dispersion weights
                        // 色散只留四角/高曲率,整边色散=彩虹描边
                        float cs = (centered.x * centered.y)
                            / max(halfSize.x * halfSize.y, 1.0);
                        float2 disp = grad * caPx * edge
                            * sign(cs) * pow(abs(cs), 1.6);
                        col = half3(0.0);
                        half3 c1 = sampleAt(sp + disp);
                        col.r += c1.r / 3.5;
                        half3 c2 = sampleAt(sp + disp * 0.6667);
                        col.r += c2.r / 3.5; col.g += c2.g / 7.0;
                        half3 c3 = sampleAt(sp + disp * 0.3333);
                        col.r += c3.r / 3.5; col.g += c3.g / 3.5;
                        col.b += c3.b / 7.0;
                        half3 c4 = sampleAt(sp);
                        col.g += c4.g / 3.5;
                        half3 c5 = sampleAt(sp - disp * 0.3333);
                        col.g += c5.g / 3.5; col.b += c5.b / 3.0;
                        half3 c6 = sampleAt(sp - disp * 0.6667);
                        col.b += c6.b / 3.0;
                        half3 c7 = sampleAt(sp - disp);
                        col.r += c7.r / 7.0; col.b += c7.b / 3.0;
                    } else {
                        col = sampleAt(sp);
                    }
                    // 五层:中心柔(预模糊)边缘清(锐图折射);
                    // 药丸模糊比0.42,比胶囊更透
                    float blurAmt = smoothstep(edgeBandPx * 0.25,
                        edgeBandPx * 1.6, distIn)
                        * mix(0.92, 0.42, pillBoost);
                    col = mix(col, sampleBlur(fragCoord),
                        half(clamp(blurAmt, 0.0, 1.0)));
                    // vibrancy: saturation 172% (debug-console param)
                    half luma = dot(col, half3(0.299, 0.587, 0.114));
                    col = mix(half3(luma), col, half(1.72));
                    // adaptive contrast: tame backdrop contrast a bit
                    col = mix(col, half3(luma), half(0.08));
                    float v = clamp(p.y / max(size.y, 1.0), 0.0, 1.0);
                    float u = clamp(p.x / max(size.x, 1.0), 0.0, 1.0);
                    // surface tint: adaptive, very faint (not frosted)
                    half3 tintTarget = bright > 0.5
                        ? half3(1.0) : half3(0.05);
                    float tintAmt = mix(
                        0.04 + 0.05 * edge,
                        mix(0.06, 0.02, press) + 0.05 * edge,
                        pillBoost);
                    col = mix(col, tintTarget, half(tintAmt));
                    col = mix(col, half3(envColor), half(0.03));
                    // top wide specular, follows pill/drag (specPos)
                    float spec = exp(-pow((u - specPos) * 2.1, 2.0))
                        * pow(clamp(1.0 - v, 0.0, 1.0), 2.0);
                    col += half(spec * mix(0.10, 0.16, press));
                    // Fresnel rim + angle-faded highlight (Kyant)
                    float rim = smoothstep(2.5, 0.0, abs(sd + 1.0));
                    float hl = pow(abs(dot(grad, float2(0.0, -1.0))), 2.0);
                    float fres = pow(edge, 3.0);
                    col += half(rim * hl * mix(0.32, 0.52, press)
                        + fres * 0.10 * (0.4 + 0.6 * hl));
                    // bottom inner shadow = glass thickness
                    col *= half(1.0 - pow(v, 3.0) * 0.13
                        - smoothstep(0.86, 1.0, v) * 0.08);
                    col += half(pow(clamp(1.0 - v, 0.0, 1.0), 3.0) * 0.04);
                    float alpha = mix(
                        mix(0.72, 0.96, pow(edge, 1.5)),
                        mix(mix(0.50, 0.68, press), 0.96, pow(edge, 1.5)),
                        pillBoost);
                    half3 pc = clamp(col, half3(0.0), half3(1.0))
                        * half(alpha);
                    return half4(pc, half(alpha));
                }
            """
        }
    }

    /** 返回是否成功;失败已 restore,调用方不要再隐藏原底栏。 */
    private fun rebuildItems(root: ViewGroup): Boolean {
        val cap = capsule ?: return false
        val bar = originalBar ?: return false
        val items = filteredItems(bar)
        if (items.isEmpty()) {
            warnOnce("胶囊条目为空(过滤后),恢复原底栏")
            restore()
            if (attempts.get() >= MAX_ATTEMPTS) gaveUp.set(true)
            return false
        }
        itemViews = items.map { it.first }
        itemOriginalIndices = items.map { it.third }
        currentLabels = items.map { it.second }
        cap.removeAllViews()
        cap.onDragSelect = { pos ->
            try {
                items.getOrNull(pos)?.first?.performClick()
                // animate=true:松手 shrink 走弹簧,别瞬间重置
                setSelectedCapsulePos(pos, animate = true)
                KuLog.count("$TAG.dragSelect")
            } catch (t: Throwable) {
                KuLog.e(TAG, "胶囊拖动选中失败 pos=$pos", t)
            }
        }
        cap.onPillProgress = { centerX, _ ->
            lastPillCenterX = centerX
            // 顶部宽高光跟药丸走(v0.3.9)
            if (cap.width > 0) {
                glassDrawable?.specPos = (centerX / cap.width).coerceIn(0f, 1f)
            }
            applyContinuousTint()
        }
        val ctx = root.context
        items.forEachIndexed { pos, (item, label, _) ->
            val tv = TextView(ctx).apply {
                text = label
                // v0.2.5 细长胶囊:紧凑文字药丸,触摸区 50dp 高
                textSize = 15f
                gravity = Gravity.CENTER
                minimumWidth = dp(ctx, 92)
                minimumHeight = dp(ctx, ITEM_MIN_HEIGHT_DP)
                setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
                isClickable = true
                // 按压动效:按下缩、松手弹簧回弹(不拦截点击)
                // v0.3.4 无按压弹跳(拖动由 CapsuleLayout 接管)
                setOnTouchListener { _, _ -> false }
                setOnClickListener {
                    try {
                        item.performClick()
                        setSelectedCapsulePos(pos)
                        KuLog.count("$TAG.click")
                    } catch (t: Throwable) {
                        KuLog.e(TAG, "胶囊点击转发失败 label=$label", t)
                    }
                }
            }
            cap.addView(tv)
            // 酷安式中间独立 + 圆钮(2 tab 时插在中间,点开 KuBox 设置)
            if (pos == 0 && items.size == 2) {
                val plus = TextView(ctx).apply {
                    text = "+"
                    textSize = 22f
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    minimumWidth = dp(ctx, 46)
                    minimumHeight = dp(ctx, 46)
                    background = android.graphics.drawable.GradientDrawable()
                        .apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(Color.argb(70, 255, 255, 255))
                            setStroke(dp(ctx, 1), Color.argb(160, 255, 255, 255))
                        }
                    setOnClickListener {
                        try {
                            val intent = android.content.Intent()
                                .setClassName(
                                    "simple.hook.kubox",
                                    "simple.hook.kubox.ui.SettingsActivity"
                                )
                                .addFlags(
                                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                )
                            ctx.startActivity(intent)
                        } catch (t: Throwable) {
                            KuLog.e(TAG, "打开 KuBox 设置失败", t)
                        }
                    }
                }
                val lp = LinearLayout.LayoutParams(dp(ctx, 46), dp(ctx, 46))
                lp.leftMargin = dp(ctx, 4); lp.rightMargin = dp(ctx, 4)
                cap.addView(plus, lp)
            }
        }
        cap.tabIndices = if (items.size == 2) listOf(0, 2)
            else items.indices.toList()
        setSelectedCapsulePos(selectedCapsulePos.coerceIn(0, items.size - 1), animate = false)
        return true
    }

    /**
     * 条目文案:收集子树内全部非空文本,优先非角标文案
     * (折扣气泡/纯数字红点不算标题),避免把「5.5折」当 tab 名。
     */
    private fun findLabel(item: View): String? {
        val texts = mutableListOf<String>()
        var budget = 60
        fun walk(v: View, depth: Int) {
            if (budget-- <= 0 || depth > MAX_SCAN_DEPTH) return
            if (v is TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) texts.add(t)
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(item, 0)
        return texts.firstOrNull { !DISCOUNT_REGEX.matches(it) && !it.all { c -> c.isDigit() } }
            ?: texts.firstOrNull()
    }

    /** 宿主 tab 索引 -> 胶囊位置(经原下标映射;隐藏 tab 无高亮)。 */
    private fun setSelectedFromHost(hostIndex: Int) {
        val pos = itemOriginalIndices.indexOf(hostIndex)
        if (pos < 0) {
            KuLog.d(TAG, "onMainTabChanged 索引 $hostIndex 不在胶囊条目 $itemOriginalIndices,忽略")
            return
        }
        setSelectedCapsulePos(pos)
    }

    private fun setSelectedCapsulePos(pos: Int, animate: Boolean = true) {
        val cap = capsule ?: return
        if (pos < 0 || pos >= cap.childCount) return
        val changed = pos != selectedCapsulePos
        selectedCapsulePos = pos
        // 药丸 drawable 只建一次,滑动靠 CapsuleLayout 动画
        var pill = pillDrawable
        if (pill == null) {
            pill = LiquidGlassDrawable(
                cap.context.resources.displayMetrics.density, isPill = true
            ).apply { bendScale = 1.25f }
            pillDrawable = pill
            lastBackdrop?.let { pill.setBackdrop(it, cap.pillLeftPx(), cap.pillTopPx(), blurBmp) }
        }
        cap.pillDrawable = pill
        for (i in 0 until itemViews.size) {
            val tv = cap.getChildAt(cap.tabChildIndex(i)) as? TextView ?: continue
            tv.background = null
            tv.animate().cancel()
        }
        // 同位置也走弹簧(松手 shrink/点按 pop),不瞬间重置
        cap.movePillTo(pos, animate)
        cap.post { applyContinuousTint() }
    }

    /**
     * 文字对比度按背景亮度自适应(v0.3.1):暗底白字+黑影,
     * 亮底黑字+白影;选中字在高亮白药丸上恒黑字加粗。
     * 旧版恒黑字,暗色页上直接看不见。
     */
    private fun applyTextContrast() = applyContinuousTint()

    /**
     * 连续染色(v0.3.8 微信水滴):按药丸中心对每个条目的覆盖度
     * 插值颜色/缩放,盖到哪蓝到哪,不再 nearestPos 整块跳变。
     * 基础色按 backdrop 亮度自适应(暗底白字/亮底黑字)。
     */
    private fun applyContinuousTint() {
        val cap = capsule ?: return
        val bright = glassDrawable?.brightFactor ?: 0.5f
        val darkBg = bright < 0.45f
        val base = if (darkBg) Color.argb(242, 255, 255, 255)
            else Color.rgb(24, 26, 34)
        val blue = Color.rgb(0, 145, 255)
        var center = lastPillCenterX
        if (center <= 0f) {
            val sel = cap.getChildAt(cap.tabChildIndex(selectedCapsulePos))
            if (sel != null && sel.width > 0) {
                center = sel.left + sel.width / 2f
                lastPillCenterX = center
            }
        }
        for (i in 0 until itemViews.size) {
            val tv = cap.getChildAt(cap.tabChildIndex(i)) as? TextView
                ?: continue
            val itemCenter = tv.left + tv.width / 2f
            val covRaw = if (tv.width > 0 && center > 0f)
                (1f - kotlin.math.abs(center - itemCenter) /
                    (tv.width * 0.95f)).coerceIn(0f, 1f)
            else if (i == selectedCapsulePos) 1f else 0f
            val cov = covRaw * covRaw * (3f - 2f * covRaw)
            tv.setTextColor(blendColor(base, blue, cov))
            tv.typeface = if (cov > 0.45f) Typeface.DEFAULT_BOLD
                else Typeface.DEFAULT
            val sc = 1f + 0.08f * cov
            tv.scaleX = sc; tv.scaleY = sc
            if (darkBg) tv.setShadowLayer(4f, 0f, 1f, Color.argb(170, 0, 0, 0))
            else tv.setShadowLayer(3f, 0f, 1f, Color.argb(150, 255, 255, 255))
        }
    }

    private fun blendColor(a: Int, b: Int, t: Float): Int {
        fun ch(ca: Int, cb: Int) = (ca + (cb - ca) * t).toInt()
        return Color.argb(
            ch(Color.alpha(a), Color.alpha(b)),
            ch(Color.red(a), Color.red(b)),
            ch(Color.green(a), Color.green(b)),
            ch(Color.blue(a), Color.blue(b))
        )
    }

    private fun restore() {
        try {
            layoutListener?.let { l ->
                attachedRoot?.removeOnLayoutChangeListener(l)
                listenerPlayer?.removeOnLayoutChangeListener(l)
            }
            // 还原被隐藏的底栏容器/气泡与背景层高度
            earlyHiddenViews.forEach {
                it.alpha = 1f
                if (it.visibility == View.INVISIBLE) {
                    it.visibility = View.VISIBLE
                }
            }
            earlyHiddenViews.clear()
            suppressVisibilityMirror = true
            try {
                hiddenViews.forEach {
                    it.visibility = View.VISIBLE
                    it.alpha = 1f
                }
            } finally {
                suppressVisibilityMirror = false
            }
            // 还原背景裁剪(替换式 setClipToPlayingBar)
            val origClip = bgOrigClipToPlayer
            if (origClip != null) {
                try {
                    bgView?.javaClass?.getMethod(
                        "setClipToPlayingBar", Boolean::class.javaPrimitiveType
                    )?.invoke(bgView, origClip)
                } catch (t: Throwable) {
                    KuLog.d(TAG, "还原 setClipToPlayingBar 失败: ${t.javaClass.simpleName}")
                }
            }
            bgView?.let { bg ->
                bg.visibility = bgOrigVisibility
                bg.alpha = bgOrigAlpha
                bg.translationY = 0f
                bg.layoutParams?.let { lp ->
                    lp.height = bgOriginalHeight
                    if (lp is FrameLayout.LayoutParams) lp.gravity = bgOriginalGravity
                    bg.layoutParams = lp
                }
            }
            // 还原播放条上移(v0.2.4 互换位置)+悬浮圆角样式(v0.2.5)
            playerView?.translationY = 0f
            restorePlayerStyle()
            synchronized(this) { frameLoopOn = false }
            glassDrawable = null
            pillDrawable = null
            reuseBmp?.let { if (!it.isRecycled) it.recycle() }
            reuseBmp = null; reuseCanvas = null
            blurBmp?.let { if (!it.isRecycled) it.recycle() }
            blurBmp = null; blurPixels = null; blurTmp = null
            lastBackdrop?.let { if (it !== reuseBmp && !it.isRecycled) it.recycle() }
            lastBackdrop = null
            (capsule?.parent as? ViewGroup)?.removeView(capsule)
        } catch (t: Throwable) {
            KuLog.e(TAG, "恢复原底栏异常", t)
        }
        hiddenViews.clear()
        resumeViews.clear()
        bgView = null
        playerView = null
        lockedPlayerHeightPx = 0
        initialPlayerHeightPx = 0
        lockedPlayer = null
        bgTargetHeightPx = 0
        layoutListener = null
        listenerPlayer = null
        capsule = null
        originalBar = null
        replacedContainer = null
        capsuleParent = null
        replacementMode = false
        bgOrigClipToPlayer = null
        attachedRoot = null
        itemViews = emptyList()
        itemOriginalIndices = emptyList()
        currentLabels = emptyList()
    }

    /**
     * 运行时 dump 子 view 结构供对照定位:仅 DEBUG 开时、每进程最多一次、
     * 最多 MAX_DUMP_LINES 行,含尺寸/位置(白块类问题靠它定位)。
     * 正常模式零输出。
     */
    private fun dumpTreeOnce(root: View) {
        if (!Prefs.get(Prefs.KEY_LOG_DEBUG)) return
        if (!dumpedOnce.compareAndSet(false, true)) return
        var lines = 0
        fun walk(v: View, depth: Int) {
            if (lines >= MAX_DUMP_LINES || depth > 3) return
            lines++
            KuLog.d(
                TAG,
                "  ".repeat(depth) + v.javaClass.name + " vis=" + v.visibility +
                    " h=" + v.height + " top=" + v.top +
                    " lpH=" + (v.layoutParams?.height ?: -999)
            )
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        KuLog.d(TAG, "视图树 dump 结束(限 $MAX_DUMP_LINES 行,每进程一次)")
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density + 0.5f).toInt()
}
