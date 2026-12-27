package com.jimmy0933.myplayer

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var externalVideoRequest by mutableStateOf<ExternalVideoRequest?>(null)
    private var nextExternalRequestId = 0

    private val networkChanges = object : android.net.ConnectivityManager.NetworkCallback() {
        private var current: android.net.Network? = null
        override fun onAvailable(network: android.net.Network) {
            if (current != null && current != network) CloudDrive.dropIdleConnections()
            current = network
        }
    }

    override fun onStart() {
        super.onStart()
        CloudImages.appVisible = true
        CloudDrive.dropIdleConnections()
        runCatching {
            getSystemService(android.net.ConnectivityManager::class.java)
                .registerDefaultNetworkCallback(networkChanges)
        }
    }

    override fun onStop() {
        CloudImages.appVisible = false
        runCatching {
            getSystemService(android.net.ConnectivityManager::class.java)
                .unregisterNetworkCallback(networkChanges)
        }
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        externalVideoRequest = ExternalVideoIntents.parse(intent, ++nextExternalRequestId)
        if (intent?.getBooleanExtra(DuplicateRun.SHOW, false) == true) DuplicateRun.open = true
        window.statusBarColor = android.graphics.Color.rgb(11, 17, 32)
        window.navigationBarColor = android.graphics.Color.rgb(11, 17, 32)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = UiColors.Lavender,
                secondary = UiColors.Mint,
                background = UiColors.Background,
                surface = UiColors.Panel,
                onBackground = Color.White,
                onSurface = Color.White
            )) { MyPlayerApp(externalVideoRequest) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(DuplicateRun.SHOW, false)) DuplicateRun.open = true
        externalVideoRequest = ExternalVideoIntents.parse(intent, ++nextExternalRequestId)
    }
}

/** Settings found and shown to the user before anything is applied. */
private data class SettingsOffer(
    val settings: SavedSettings,
    /** From Documents/MyPlayer, not picked by hand. */
    val usualPlace: Boolean = false,
    /** Google account they were read from, with the file's checksum. */
    val cloud: String? = null, val md5: String? = null,
    val justAdded: Boolean = false
)

private fun requiredPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    Build.VERSION.SDK_INT >= 33 -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

private fun hasLibraryPermission(activity: Activity): Boolean =
    requiredPermissions().any {
        activity.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

@Composable
private fun MyPlayerApp(externalRequest: ExternalVideoRequest?) {
    val context = LocalContext.current
    val activity = context as Activity
    val prefs = remember { context.getSharedPreferences("my_player_preferences", Activity.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var gallery by remember { mutableStateOf(emptyList<LocalMedia>()) }
    var loading by remember { mutableStateOf(true) }
    var refreshing by remember { mutableIntStateOf(0) }
    var permissionAsked by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("本機離線播放 · 影片與照片不會上傳") }
    // Restore the previously browsed tab and folder on the next app launch.
    var typeFilter by remember { mutableStateOf(prefs.getString("gallery_type", "全部") ?: "全部") }
    var browserMode by remember { mutableStateOf(
        // The 收藏 tab no longer exists; someone who left the app there starts in 資料夾.
        prefs.getString("gallery_mode", "資料夾")?.takeIf { it != "收藏" } ?: "資料夾") }
    var folder by remember { mutableStateOf(
        FolderNavigation.normalize(prefs.getString("gallery_folder", "") ?: "")
    ) }
    var search by remember { mutableStateOf(prefs.getString("search", "") ?: "") }
    var sort by remember { mutableStateOf(prefs.getString("sort", "最新") ?: "最新") }
    var listMode by remember { mutableStateOf(prefs.getBoolean("list", false)) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var favorites by remember { mutableStateOf(prefs.getStringSet("favorites", emptySet())!!.toSet()) }
    var favoriteFolders by remember { mutableStateOf(prefs.getStringSet("favorite_folders", emptySet())!!.toSet()) }
    var viewerItems by remember {
        mutableStateOf<List<LocalMedia>?>(
            externalRequest?.let { listOf(ExternalVideoIntents.asMedia(context, it)) }
        )
    }
    var openedExternally by remember { mutableStateOf(externalRequest != null) }
    var viewerIndex by remember { mutableIntStateOf(0) }
    // Pending focus also survives the process being stopped during playback.
    var focusOnReturn by remember {
        mutableStateOf(prefs.getString("pending_gallery_focus_key", null))
    }
    var playedVideos by remember {
        mutableStateOf(prefs.getStringSet("played_video_keys", emptySet())?.toSet() ?: emptySet())
    }
    // Stable video key of the latest video that actually began playback.
    // Unlike the pending gallery focus, this is not cleared on navigation.
    var lastPlayedVideoKey by remember {
        mutableStateOf(prefs.getString("last_played_video_key", null))
    }
    var showSettings by remember { mutableStateOf(false) }
    var showFolderPicker by remember { mutableStateOf(false) }
    var operation by remember { mutableStateOf("複製") }
    var operationItems by remember { mutableStateOf(emptyList<LocalMedia>()) }
    var deleteQueue by remember { mutableStateOf(emptyList<LocalMedia>()) }
    var activeDelete by remember { mutableStateOf(emptyList<LocalMedia>()) }
    var moveQueue by remember { mutableStateOf(emptyList<LocalMedia>()) }
    var activeMove by remember { mutableStateOf(emptyList<LocalMedia>()) }
    var moveTarget by remember { mutableStateOf("") }
    var movedCount by remember { mutableIntStateOf(0) }
    var moveErrors by remember { mutableStateOf(emptyList<String>()) }
    var operationErrors by remember { mutableStateOf(emptyList<String>()) }
    var showRepairPrompt by remember { mutableStateOf<LocalMedia?>(null) }
    var progressSize by remember { mutableFloatStateOf(PlayerMath.progressScale(prefs.getFloat("progress_size", 1f))) }
    var progressOpacity by remember { mutableFloatStateOf(PlayerMath.progressOpacity(prefs.getFloat("progress_opacity", .72f))) }
    var progressBottomOffset by remember {
        mutableFloatStateOf(PlayerMath.progressBottomOffsetDp(prefs.getFloat("progress_bottom_offset", 0f)))
    }
    var showPlayButton by remember { mutableStateOf(prefs.getBoolean("progress_play_button", false)) }
    var progressHideDelay by remember {
        mutableIntStateOf(PlayerMath.progressHideDelaySeconds(prefs.getInt("progress_hide_delay_seconds", 5)))
    }

    var wifiOnly by remember { mutableStateOf(TransferNetwork.wifiOnly(context)) }

    // Optional Google Drive backup (drive.file scope: only files this app uploaded).
    // The list was read completely since the app started (not only from the saved copy).
    var cloudFresh by remember { mutableStateOf(false) }
    var cloudMedia by remember { mutableStateOf(emptyList<LocalMedia>()) }
    // Result of 檢查備份: what was checked, how many files, which are not in the cloud.
    var backupCheck by remember { mutableStateOf<Triple<String, Int, List<LocalMedia>>?>(null) }
    var cloudFolders by remember { mutableStateOf(emptySet<String>()) }
    // Move/copy inside Google Drive: "移動"/"複製" and the chosen backups.
    // Drive folder whose new name is being typed.
    var cloudFolderRename by remember { mutableStateOf<String?>(null) }
    // Whole Drive folder waiting for a destination: "移動"/"複製" and its path.
    var cloudFolderMove by remember { mutableStateOf<Pair<String, String>?>(null) }
    var cloudTransfer by remember { mutableStateOf<Pair<String, List<LocalMedia>>?>(null) }
    var cloudLoading by remember { mutableStateOf(false) }
    var cloudStatus by remember { mutableStateOf("") }
    var cloudTrashItems by remember { mutableStateOf(emptyList<LocalMedia>()) }
    var cloudFolder by remember { mutableStateOf("") }
    // Whole-folder delete: path + local items, and the folder to tidy afterwards.
    var folderDeleteRequest by remember { mutableStateOf<Pair<String, List<LocalMedia>>?>(null) }
    var folderToTidy by remember { mutableStateOf<String?>(null) }
    var cloudTrashFolder by remember { mutableStateOf<String?>(null) }
    // Actions waiting for Google's sign-in sheet. Only one sheet may be open:
    // a second launch would make Google cancel the first (status 16).
    val pendingCloudActions = remember { mutableListOf<suspend () -> Unit>() }
    var cloudAuthOpen by remember { mutableStateOf(false) }
    // Which account the open consent sheet is for.
    var cloudAuthAccount by remember { mutableStateOf<String?>(null) }
    var cloudAccountCount by remember { mutableIntStateOf(CloudDrive.accounts(context).size) }
    var afterAccountAdded by remember { mutableStateOf<(suspend () -> Unit)?>(null) }
    var showCloudAccounts by remember { mutableStateOf(false) }
    var accountsVersion by remember { mutableIntStateOf(0) }
    var accountQuotas by remember { mutableStateOf(mapOf<String, AccountStatus>()) }

    // Every user-facing result/error also goes into the copyable debug log.
    LaunchedEffect(notice) { if (notice.isNotBlank()) AppLog.i("Notice", notice) }
    // Counts presses of Back: a message about what was done before does not follow along.
    var backSteps by remember { mutableIntStateOf(0) }
    LaunchedEffect(operationErrors) {
        if (operationErrors.isNotEmpty()) {
            // "name：reason": only the reasons; the masked names were logged when they failed.
            AppLog.w("Files", "失敗 ${operationErrors.size} 個：" +
                operationErrors.map { it.substringAfterLast('：') }.distinct().take(10).joinToString("；"))
        }
    }

    LaunchedEffect(externalRequest?.requestId) {
        // Receive a new external video without navigating through the gallery.
        if (externalRequest != null) {
            openedExternally = true
            viewerItems = listOf(ExternalVideoIntents.asMedia(context, externalRequest))
            viewerIndex = 0
        }
    }
    fun closeViewer() {
        if (openedExternally) activity.finish() else {
            // Return to the actual last video, including after up/down video swipes.
            focusOnReturn = viewerItems?.getOrNull(viewerIndex)?.key
            focusOnReturn?.let {
                prefs.edit().putString("pending_gallery_focus_key", it).apply()
            }
            viewerItems = null
        }
    }
    fun refresh() { refreshing++ }
    fun persistFavorites(value: Set<String>) {
        favorites = value
        prefs.edit().putStringSet("favorites", value).apply()
    }
    fun persistFavoriteFolders(value: Set<String>) {
        favoriteFolders = value
        prefs.edit().putStringSet("favorite_folders", value).apply()
    }
    val permissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()) {
        permissionAsked = true
        refresh()
    }
    LaunchedEffect(Unit) {
        if (!openedExternally && !hasLibraryPermission(activity) && !permissionAsked) {
            permissionAsked = true
            permissionsLauncher.launch(requiredPermissions())
        }
    }
    LaunchedEffect(refreshing, openedExternally) {
        if (!openedExternally) {
            loading = true
            gallery = MediaLibrary.load(context)
        }
        loading = false
    }
    // Both the gallery and viewer can follow the device's orientation.
    // Keep the same Activity and media state when the screen rotates.
    DisposableEffect(activity) {
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR
        onDispose { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }
    val visible = remember(gallery, cloudMedia, cloudFolder, typeFilter, browserMode, folder, search, sort) {
        (if (browserMode == "雲端") cloudMedia else gallery).filter { item ->
            val isType = when (typeFilter) {
                "影片" -> item.isVideo
                "照片" -> !item.isVideo
                else -> true
            }
            val isFolder = when (browserMode) {
                "資料夾" -> FolderNavigation.isDirect(item.relativePath, folder)
                // Search in the cloud tab looks through every cloud folder.
                "雲端" -> search.isNotBlank() || FolderNavigation.isDirect(item.relativePath, cloudFolder)
                else -> true
            }
            val isSearch = search.isBlank() ||
                item.name.contains(search, ignoreCase = true) ||
                item.relativePath.contains(search, ignoreCase = true)
            isType && isFolder && isSearch
        }.let { entries ->
            when (sort) {
                "名稱" -> entries.sortedBy { it.name.lowercase() }
                "大小" -> entries.sortedByDescending { it.size }
                "最舊" -> entries.sortedBy { it.dateAdded }
                DATE_GROUP_SORT -> entries.sortedByDescending { it.dateAdded }
                else -> entries.sortedByDescending { it.dateAdded }
            }
        }
    }

    val cloudAuthLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val actions = pendingCloudActions.toList()
        pendingCloudActions.clear()
        cloudAuthOpen = false
        val account = cloudAuthAccount
        cloudAuthAccount = null
        if (result.resultCode == Activity.RESULT_OK && account != null) {
            runCatching { CloudDrive.completeAuthorization(activity, result.data, account) }
                .onSuccess {
                    AppLog.i("Cloud", "Google 授權成功，執行 ${actions.size} 個等待中的動作")
                    actions.forEach { action -> scope.launch { action() } }
                    // A backup paused for this reconnect goes on by itself.
                    scope.launch(Dispatchers.IO) {
                        if (CloudBackupWorker.stalled(context)) CloudBackupWorker.resume(context)
                        if (CloudRestoreWorker.stalled(context)) CloudRestoreWorker.resume(context)
                    }
                }
                .onFailure {
                    AppLog.e("Cloud", "Google 登入結果無法解析", it)
                    notice = "Google 登入失敗：${it.message ?: "請再試一次"}"
                }
        } else {
            cloudLoading = false
            // Google also returns "canceled" for setup errors; read its real status code.
            val extras = result.data?.extras?.keySet()?.joinToString().orEmpty()
            val reason = CloudDrive.authorizationError(activity, result.data)
            val code = (reason as? com.google.android.gms.common.api.ApiException)?.statusCode
            AppLog.w("Cloud", "Google 授權畫面結束 resultCode=${result.resultCode} " +
                "statusCode=$code data=${result.data != null} extras=[$extras]", reason)
            notice = when (code) {
                10 -> "Google 登入設定錯誤（10）：Google Cloud 找不到符合套件名稱與 SHA-1 的 Android OAuth 用戶端"
                12500, 8 -> "Google 登入失敗（$code），請稍後再試；仍失敗請複製除錯紀錄回報"
                7 -> "Google 登入失敗（7）：網路連線問題"
                null, 12501, 16 -> "Google 登入畫面已關閉（${code ?: "無代碼"}），請再試一次"
                else -> "Google 登入失敗（$code）：${reason?.message.orEmpty()}"
            }
        }
    }
    /**
     * Runs [action]; whenever it needs Google's consent for an account
     * ([CloudAuthRequired]), shows that sheet and runs it again afterwards.
     * Only one sheet is open at a time; other actions wait for it.
     */
    fun withCloud(action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (e: CloudAuthRequired) {
                AppLog.i("Cloud", "需要 Google 授權畫面")
                val pending = e.result.pendingIntent
                if (pending == null) {
                    cloudLoading = false
                    notice = "無法開啟 Google 登入畫面"
                } else {
                    pendingCloudActions += action
                    if (!cloudAuthOpen) {
                        cloudAuthOpen = true
                        cloudAuthAccount = e.account
                        cloudAuthLauncher.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                    } else AppLog.i("Cloud", "登入畫面已開啟，動作排入等待")
                }
            } catch (e: Exception) {
                cloudLoading = false
                AppLog.e("Cloud", "Google 雲端操作失敗", e)
                // ApiException 10 = the app's Android OAuth client is missing or its SHA-1 differs.
                val text = e.message ?: e.javaClass.simpleName
                cloudStatus = "Google 雲端連線失敗"
                notice = if (text.startsWith("10:")) "Google 登入設定錯誤（10）：請在 Google Cloud 建立 Android OAuth 用戶端"
                    else "Google 雲端連線失敗：$text"
            }
        }
    }
    // Read settings waiting for the user's yes.
    var settingsImport by remember { mutableStateOf<SettingsOffer?>(null) }
    /** After a reinstall the main account may be added as a normal one: offer what it holds. */
    fun offerSettingsOf(email: String) {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatching { MainAccount.read(context, email) }
                    .onFailure { AppLog.w("Settings", "讀取雲端設定失敗", it) }.getOrNull()
            }?.let { settingsImport = SettingsOffer(it.settings, cloud = email, md5 = it.md5, justAdded = true) }
        }
    }
    // Adding an account: Android's account picker, then Drive consent for it.
    val chooseAccountLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val then = afterAccountAdded
        afterAccountAdded = null
        val name = result.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)
        if (result.resultCode != Activity.RESULT_OK || name.isNullOrBlank()) {
            cloudLoading = false
            notice = "已取消新增帳號"
        } else {
            withCloud {
                withContext(Dispatchers.IO) { CloudDrive.tokenBlocking(context, name) }
                val isNew = name !in CloudDrive.accounts(context)
                CloudDrive.addAccount(context, name)
                cloudAccountCount = CloudDrive.accounts(context).size
                if (isNew && MainAccount.email(context) == null) offerSettingsOf(name)
                notice = if (isNew) "已新增雲端帳號（共 $cloudAccountCount 個）" else "此帳號已在清單中"
                then?.invoke()
            }
        }
    }
    fun addCloudAccount(then: (suspend () -> Unit)? = null) {
        afterAccountAdded = then
        runCatching {
            chooseAccountLauncher.launch(android.accounts.AccountManager.newChooseAccountIntent(
                null, null, arrayOf("com.google"), null, null, null, null))
        }.onFailure { notice = "無法開啟帳號選擇畫面"; AppLog.e("Cloud", "帳號選擇畫面失敗", it) }
    }
    /** Like [withCloud], but first asks for an account if the pool is empty. */
    fun withAccounts(action: suspend () -> Unit) {
        if (CloudDrive.accounts(context).isEmpty()) addCloudAccount(action) else withCloud(action)
    }
    // The move, copy or delete running in Drive: shown as a progress bar on every tab.
    var cloudWork by remember { mutableStateOf<CloudWork?>(null) }
    var cloudStop by remember { mutableStateOf(false) }
    /** True (with a message) while another move, copy or delete is still running. */
    fun cloudWorkRunning(): Boolean {
        val running = cloudWork ?: return false
        notice = "雲端${running.kind}還在進行，請等它完成"
        return true
    }
    /** Runs [action] off the main thread with the progress bar up. */
    suspend fun <T> withCloudWork(kind: String, action: suspend () -> T): T {
        cloudStop = false
        cloudWork = CloudWork(kind)
        try {
            return withContext(Dispatchers.IO) { action() }
        } finally {
            cloudWork = null
        }
    }
    var connectRequest by remember { mutableIntStateOf(0) }
    // Set after the user chose to connect accounts later: the next read does not ask again.
    var quietLoad by remember { mutableStateOf(false) }
    fun loadCloud() {
        val ask = !quietLoad
        quietLoad = false
        cloudLoading = true
        cloudStatus = "正在讀取 Google 雲端…"
        withAccounts {
            cloudLoading = true
            val listing = withContext(Dispatchers.IO) { CloudDrive.listAll(context) }
            // An account that cannot be read right now keeps its last known files.
            val kept = cloudMedia.filter { it.cloudAccount in listing.unread }
            cloudMedia = if (kept.isEmpty()) listing.items
                else (listing.items + kept).sortedByDescending { it.dateAdded }
            cloudFolders = if (listing.unread.isEmpty()) listing.folders else cloudFolders + listing.folders
            cloudFresh = listing.unread.isEmpty()
            val items = cloudMedia
            val folders = cloudFolders
            scope.launch(Dispatchers.IO) { CloudListCache.save(context, items, folders) }
            val accounts = CloudDrive.accounts(context).size
            cloudStatus = "Google 雲端 · ${cloudMedia.size} 個備份 · $accounts 個帳號" +
                if (listing.needAuth.isNotEmpty()) " · ${listing.needAuth.size} 個需重新連結" else ""
            cloudLoading = false
            if (listing.errors.isNotEmpty()) notice = "部分帳號讀取失敗：${listing.errors.first()}"
            // Ask to reconnect; the list reloads afterwards. Several accounts are
            // connected in one go, instead of reading all of them again after each.
            if (ask && listing.needAuth.size > 1) connectRequest++
            else if (ask) listing.needAuth.firstOrNull()?.let { throw it }
        }
    }
    // ---- Settings file: survives removing the app, see SettingsFile. ----
    var settingsFileVersion by remember { mutableIntStateOf(0) }
    var resumed by remember { mutableIntStateOf(0) }
    androidx.lifecycle.compose.LifecycleResumeEffect(Unit) {
        resumed++
        onPauseOrDispose { }
    }
    fun tell(message: String) {
        notice = message
        // The settings screen covers the notice line.
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_LONG).show()
    }
    DisposableEffect(Unit) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in SettingsFile.watched) settingsFileVersion++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    LaunchedEffect(settingsFileVersion, loading, resumed) {
        if (loading || openedExternally || !prefs.getBoolean(SettingsFile.LINKED, false)) return@LaunchedEffect
        delay(1500) // several quick changes become one write
        val items = gallery
        withContext(Dispatchers.IO) {
            if (MediaOperations.hasAllFilesAccess()) runCatching {
                SettingsFile.save(SettingsFile.collect(context, items), keepOld = false)
            }.onFailure { AppLog.w("Settings", "設定檔更新失敗", it) }
        }
    }
    // ---- Main account: the same settings in Google Drive, see MainAccount. ----
    var mainProblem by remember { mutableStateOf<String?>(null) }
    val mainAccount = remember(settingsFileVersion) { MainAccount.email(context) }
    var mainSavedAt by remember { mutableLongStateOf(MainAccount.savedAt(context)) }
    LaunchedEffect(settingsFileVersion, loading, resumed) {
        if (loading || openedExternally || MainAccount.email(context) == null) return@LaunchedEffect
        delay(3000)
        val items = gallery
        val error = withContext(Dispatchers.IO) {
            runCatching { MainAccount.save(context, SettingsFile.collect(context, items)) }.exceptionOrNull()
        }
        if (error != null) AppLog.w("Settings", "設定未能存到主帳號", error)
        mainSavedAt = MainAccount.savedAt(context)
        mainProblem = when (error) {
            null -> null
            is MainAccount.Changed -> "${error.message}，點這裡選擇要用哪一份"
            is CloudAuthRequired -> "需要重新連結，點這裡處理"
            else -> "尚未存到雲端，會自動再試；點這裡立即重試"
        }
    }
    // The watch history goes there too, in its own file: after starting another video,
    // after leaving the player and when the app is opened.
    LaunchedEffect(playedVideos, lastPlayedVideoKey, viewerItems == null, mainAccount, loading, resumed) {
        if (loading || openedExternally) return@LaunchedEffect
        delay(5000)
        val items = gallery
        val result = withContext(Dispatchers.IO) {
            runCatching {
                // Entries whose file came back count even without a main account.
                val back = WatchHistorySync.merge(context, items)
                WatchHistorySync.sync(context, items) || back
            }
        }
        result.onFailure {
            AppLog.w("Settings", "觀看紀錄未能存到主帳號", it)
            if (it is CloudAuthRequired) mainProblem = "需要重新連結，點這裡處理"
        }
        // Read again even after a failure: some entries may have been added before it.
        playedVideos = prefs.getStringSet("played_video_keys", emptySet()).orEmpty() + playedVideos
        if (lastPlayedVideoKey == null) lastPlayedVideoKey = prefs.getString("last_played_video_key", null)
    }
    val mainStatus = when {
        mainAccount == null -> "備份帳號清單、收藏、觀看紀錄與設定存到它的雲端，重裝後可還原"
        mainProblem != null -> mainProblem!!
        mainSavedAt == 0L -> "正在存到雲端…"
        else -> "自動儲存中 · 上次更新 " + java.text.SimpleDateFormat("M/d HH:mm", java.util.Locale.TAIWAN)
            .format(java.util.Date(mainSavedAt))
    }
    /**
     * Makes [email] the main account; settings already there are never replaced unasked.
     * [import]: only to bring settings back, so an account without any is not taken.
     */
    fun useMainAccount(email: String, import: Boolean = false) {
        withCloud {
            val remote = withContext(Dispatchers.IO) { MainAccount.read(context, email) }
            val known = MainAccount.email(context) == email
            when {
                remote != null && !(known && remote.md5 == MainAccount.seen(context)) ->
                    settingsImport = SettingsOffer(remote.settings, cloud = email, md5 = remote.md5)
                known -> resumed++ // saves again
                import -> tell("這個帳號裡沒有 My Player 的設定，請確認是不是選到別的帳號")
                else -> { MainAccount.set(context, email, null); tell("已設為主帳號，設定會自動存到它的雲端") }
            }
        }
    }
    var importingMain by remember { mutableStateOf(false) }
    val chooseMainLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()) { result ->
        val name = result.data?.getStringExtra(android.accounts.AccountManager.KEY_ACCOUNT_NAME)
        if (result.resultCode == Activity.RESULT_OK && !name.isNullOrBlank()) useMainAccount(name, importingMain)
    }
    fun chooseMain(import: Boolean) {
        importingMain = import
        runCatching {
            chooseMainLauncher.launch(android.accounts.AccountManager.newChooseAccountIntent(
                null, null, arrayOf("com.google"), null, null, null, null))
        }.onFailure { tell("無法開啟帳號選擇畫面") }
    }
    // ---- After a restore: connect every backup account, one consent sheet after another. ----
    var connecting by remember { mutableStateOf<String?>(null) }
    // Accounts that could not be connected, with the reason.
    var notConnected by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var consent by remember { mutableStateOf<kotlinx.coroutines.CompletableDeferred<androidx.activity.result.ActivityResult>?>(null) }
    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()) { consent?.complete(it) }
    fun connectAccounts() {
        if (connecting != null) return
        notConnected = emptyList()
        connecting = "正在連結備份帳號…"
        scope.launch {
            snapshotFlow { cloudAuthOpen }.first { !it }
            cloudAuthOpen = true // other actions wait instead of opening a second sheet
            val accounts = CloudDrive.accounts(context)
            val failed = mutableListOf<Pair<String, String>>()
            try {
                // Most accounts still know this app and need no tap: those go first, together.
                val turns = kotlinx.coroutines.sync.Semaphore(5)
                val open = accounts.map { email -> async(Dispatchers.IO) {
                    turns.acquire()
                    try { runCatching { CloudDrive.tokenBlocking(context, email) }.isFailure }
                    finally { turns.release() }
                } }.awaitAll().let { failures -> accounts.filterIndexed { i, _ -> failures[i] } }
                for ((index, email) in open.withIndex()) {
                    connecting = "正在連結備份帳號（${accounts.size - open.size + index + 1}/${accounts.size}）…"
                    try {
                        withContext(Dispatchers.IO) { CloudDrive.tokenBlocking(context, email) }
                    } catch (e: CloudAuthRequired) {
                        val sheet = e.result.pendingIntent
                        if (sheet == null) { failed += email to "無法開啟 Google 畫面"; continue }
                        val answer = kotlinx.coroutines.CompletableDeferred<androidx.activity.result.ActivityResult>()
                        consent = answer
                        consentLauncher.launch(IntentSenderRequest.Builder(sheet.intentSender).build())
                        val result = answer.await()
                        if (result.resultCode != Activity.RESULT_OK) failed += email to "尚未允許"
                        else runCatching { CloudDrive.completeAuthorization(activity, result.data, email) }
                            .onFailure { failed += email to (it.message ?: "連結失敗") }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.w("Cloud", "帳號 $email 無法連結", e)
                        failed += email to if (isOnline(context)) "連結失敗，可能還沒登入這支手機"
                            else "沒有網路連線"
                    }
                }
            } finally {
                connecting = null
                consent = null
                cloudAuthOpen = false
            }
            AppLog.i("Cloud", "連結備份帳號：成功 ${accounts.size - failed.size} / ${accounts.size}")
            notConnected = failed
            if (failed.isEmpty()) tell("${accounts.size} 個備份帳號都已連結")
            val waiting = pendingCloudActions.toList()
            pendingCloudActions.clear()
            waiting.forEach { withCloud(it) }
            // With accounts missing, the list is read after the user has dealt with them.
            if (failed.isEmpty()) { if (browserMode == "雲端") loadCloud() else browserMode = "雲端" }
        }
    }
    LaunchedEffect(connectRequest) { if (connectRequest > 0) connectAccounts() }
    // Restored favourites whose files have come back, e.g. downloaded from the cloud.
    LaunchedEffect(gallery) {
        val items = gallery
        if (items.isEmpty()) return@LaunchedEffect
        val (keys, rest) = withContext(Dispatchers.IO) {
            val waiting = WaitingFavorites.read(context)
            if (waiting.isEmpty()) null else SavedSettings(favorites = waiting).matchFavorites(
                items.map { SavedSettings.LocalFile(it.key,
                    FolderNavigation.normalize(it.relativePath), it.name, it.size) })
        } ?: return@LaunchedEffect
        if (keys.isEmpty()) return@LaunchedEffect
        persistFavorites(favorites + keys)
        withContext(Dispatchers.IO) { WaitingFavorites.write(context, rest) }
        AppLog.i("Settings", "找回 ${keys.size} 個收藏，還有 ${rest.size} 個等檔案回來")
    }
    // A fresh install that can see an earlier settings file offers to restore it.
    LaunchedEffect(loading, resumed) {
        if (loading || openedExternally || settingsImport != null ||
            prefs.getBoolean(SettingsFile.LINKED, false) || prefs.getBoolean(SettingsFile.DECLINED, false) ||
            CloudDrive.accounts(context).isNotEmpty() || favorites.isNotEmpty()) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            if (!SettingsFile.exists()) null
            else runCatching { SettingsFile.read(SettingsFile.file.inputStream()) }
                .onFailure { AppLog.w("Settings", "讀取設定檔失敗", it) }.getOrNull()
        }?.let { settingsImport = SettingsOffer(it, usualPlace = true) }
    }
    val exportSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            val items = gallery
            runCatching {
                withContext(Dispatchers.IO) {
                    val text = SettingsFile.collect(context, items).toJson()
                    (context.contentResolver.openOutputStream(uri, "wt")
                        ?: throw java.io.IOException("無法寫入檔案")).use { it.write(text.toByteArray()) }
                }
            }.onSuccess { tell("已匯出設定") }
                .onFailure { AppLog.w("Settings", "匯出設定失敗", it); tell("匯出設定失敗：${it.message}") }
        }
    }
    val importSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    SettingsFile.read(context.contentResolver.openInputStream(uri)
                        ?: throw java.io.IOException("無法讀取檔案"))
                }
            }.onSuccess { settingsImport = SettingsOffer(it) }
                .onFailure { AppLog.w("Settings", "讀取設定檔失敗", it); tell("匯入失敗：${it.message}") }
        }
    }
    fun pickSettingsFile() {
        runCatching { importSettingsLauncher.launch(arrayOf("*/*")) }
            .onFailure { tell("此裝置無法開啟檔案選擇畫面") }
    }
    fun changeWifiOnly(value: Boolean) {
        wifiOnly = value
        scope.launch(Dispatchers.IO) { TransferNetwork.setWifiOnly(context, value) }
    }
    fun exportSettings() {
        if (!MediaOperations.hasAllFilesAccess()) {
            // Without all-files access Android's own "save as" screen writes the file.
            runCatching { exportSettingsLauncher.launch(SettingsFile.NAME) }
                .onFailure { tell("此裝置無法開啟檔案儲存畫面") }
            return
        }
        scope.launch {
            val items = gallery
            val keepOld = !prefs.getBoolean(SettingsFile.LINKED, false)
            runCatching {
                withContext(Dispatchers.IO) { SettingsFile.save(SettingsFile.collect(context, items), keepOld) }
            }.onSuccess {
                prefs.edit().putBoolean(SettingsFile.LINKED, true).apply()
                tell("已匯出到 ${SettingsFile.PLACE}/${SettingsFile.NAME}，之後會自動更新")
            }.onFailure { AppLog.w("Settings", "匯出設定失敗", it); tell("匯出設定失敗：${it.message}") }
        }
    }
    fun importSettings() {
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                if (SettingsFile.exists()) runCatching { SettingsFile.read(SettingsFile.file.inputStream()) }
                    .onFailure { AppLog.w("Settings", "讀取設定檔失敗", it) }.getOrNull() else null
            }
            if (saved != null) settingsImport = SettingsOffer(saved, usualPlace = true) else pickSettingsFile()
        }
    }
    fun applySettings(offer: SettingsOffer) {
        val saved = offer.settings
        scope.launch {
            // Favourites are matched against this phone's files, so those must be read first.
            snapshotFlow { loading }.first { !it }
            val items = gallery
            val (keys, absent) = withContext(Dispatchers.Default) {
                saved.matchFavorites(items.map { SavedSettings.LocalFile(
                    it.key, FolderNavigation.normalize(it.relativePath), it.name, it.size) })
            }
            CloudDrive.setAccounts(context,
                SavedSettings.mergeAccounts(saved.accounts, CloudDrive.accounts(context)).filter {
                    // Added only to get at the settings: not a backup account by itself.
                    !(offer.justAdded && it == offer.cloud && it !in saved.accounts)
                })
            if (offer.cloud != null) MainAccount.set(context, offer.cloud, offer.md5)
            else if (saved.mainAccount.isNotBlank() && MainAccount.email(context) == null)
                MainAccount.set(context, saved.mainAccount, null)
            cloudAccountCount = CloudDrive.accounts(context).size
            accountsVersion++
            // Before anything is saved again, so these are never missing from a copy.
            withContext(Dispatchers.IO) {
                WaitingFavorites.write(context, WaitingFavorites.read(context) + absent)
            }
            persistFavorites(favorites + keys)
            persistFavoriteFolders(favoriteFolders + saved.favoriteFolders)
            progressSize = PlayerMath.progressScale(saved.progressSize)
            progressOpacity = PlayerMath.progressOpacity(saved.progressOpacity)
            progressBottomOffset = PlayerMath.progressBottomOffsetDp(saved.progressBottomOffset)
            progressHideDelay = PlayerMath.progressHideDelaySeconds(saved.progressHideDelay)
            showPlayButton = saved.playButton
            sort = saved.sort
            listMode = saved.listMode
            changeWifiOnly(saved.wifiOnly)
            prefs.edit().putFloat("progress_size", progressSize)
                .putFloat("progress_opacity", progressOpacity)
                .putInt("progress_hide_delay_seconds", progressHideDelay)
                .putFloat("progress_bottom_offset", progressBottomOffset)
                .putBoolean("progress_play_button", showPlayButton)
                .putString("sort", sort).putBoolean("list", listMode).apply()
            // The settings screen still shows the values from before.
            showSettings = false
            showCloudAccounts = false
            val missing = absent.size
            AppLog.i("Settings", "已匯入設定（來源：${when {
                offer.cloud != null -> "主帳號雲端"
                offer.usualPlace -> "手機 ${SettingsFile.PLACE}"
                else -> "自選檔案"
            }}）：${saved.accounts.size} 個帳號，收藏 ${keys.size} 個，找不到 $missing 個")
            tell("已匯入設定：${saved.accounts.size} 個帳號" +
                if (missing > 0) "，$missing 個收藏會在檔案回到手機後恢復" else "")
            // From here the file follows this phone; the imported one stays beside it.
            if (offer.cloud == null && MediaOperations.hasAllFilesAccess()) runCatching {
                withContext(Dispatchers.IO) { SettingsFile.save(SettingsFile.collect(context, items), keepOld = true) }
            }.onSuccess { prefs.edit().putBoolean(SettingsFile.LINKED, true).apply() }
                .onFailure { AppLog.w("Settings", "設定檔更新失敗", it) }
            if (cloudAccountCount > 0) connectAccounts()
        }
    }
    fun createCloudFolder(path: String) {
        withAccounts {
            withContext(Dispatchers.IO) {
                // One account is enough: the others get the folder when a file goes there.
                CloudDrive.authed(context, (MainAccount.backupAccounts(context) + CloudDrive.accounts(context)).first()) { token ->
                    CloudDrive.ensurePath(token, CloudDrive.folderId(token), path, mutableMapOf())
                }
            }
            cloudFolders = cloudFolders + path
            AppLog.folder(path)
            notice = "已建立雲端資料夾：$path"
        }
    }
    /** Moves or copies backups to Drive folder [target], each inside its own account. */
    fun transferInCloud(kind: String, items: List<LocalMedia>, target: String) {
        val pending = items.filter {
            kind == "複製" || FolderNavigation.normalize(it.relativePath) != target
        }
        if (pending.isEmpty()) { notice = "檔案已經在這個資料夾"; return }
        if (cloudWorkRunning()) return
        val taken = cloudMedia.filter { FolderNavigation.normalize(it.relativePath) == target }
            .map { it.name }.toMutableSet()
        withAccounts {
            selected = emptySet()
            var done = 0
            val errors = mutableListOf<String>()
            withCloudWork(kind) {
                val fallback = CloudDrive.accounts(context).first()
                val groups = pending.groupBy { it.cloudAccount ?: fallback }
                // Tokens first: a consent sheet reruns this whole action, so it must
                // come up before any file is touched. Later errors stay per file.
                groups.keys.forEach { CloudDrive.tokenBlocking(context, it) }
                for ((account, files) in groups) {
                    if (cloudStop) break
                    cloudWork = CloudWork(kind, done, pending.size, files.first().name)
                    try {
                        val folder = CloudDrive.authed(context, account) { token ->
                            CloudDrive.ensurePath(token, CloudDrive.folderId(token), target, mutableMapOf())
                        }
                        var usable = if (kind == "複製")
                            CloudDrive.authed(context, account) { CloudDrive.quota(it, account) }.usable
                            else Long.MAX_VALUE
                        for (item in files) {
                            if (cloudStop) break
                            cloudWork = CloudWork(kind, done, pending.size, item.name)
                            try {
                                if (kind == "複製" && item.size > usable)
                                    throw java.io.IOException("帳號 $account 空間不足（保留 1 GB）")
                                val name = FolderNavigation.freeName(item.name, taken)
                                CloudDrive.authed(context, account) { token ->
                                    if (kind == "複製") CloudDrive.copy(token, item, folder, target, name)
                                    else CloudDrive.move(token, item, folder, target, name)
                                }
                                taken += name
                                if (kind == "複製") usable -= item.size
                            } catch (e: Exception) {
                                AppLog.e("Cloud", "雲端${kind}失敗：${AppLog.file(item.name)} → ${AppLog.folder(target)}", e)
                                errors += "${item.name}：${e.message ?: e.javaClass.simpleName}"
                            }
                            done++
                        }
                    } catch (e: Exception) {
                        AppLog.e("Cloud", "雲端${kind}：帳號 $account 無法使用 ${AppLog.folder(target)}", e)
                        files.forEach { errors += "${it.name}：${e.message ?: e.javaClass.simpleName}" }
                        done += files.size
                    }
                }
            }
            notice = (if (done < pending.size) "已停止雲端$kind" else "雲端${kind}完成") +
                "：成功 ${done - errors.size} 個，失敗 ${errors.size} 個" +
                if (done < pending.size) "，其餘 ${pending.size - done} 個沒有$kind" else ""
            if (errors.isNotEmpty()) operationErrors = errors
            loadCloud()
        }
    }
    fun loadAccountQuotas() {
        scope.launch {
            val accounts = CloudDrive.accounts(context)
            accountQuotas = accounts.associateWith { AccountStatus() }
            // Several at a time: with many accounts one after another takes long.
            val turns = kotlinx.coroutines.sync.Semaphore(5)
            accounts.forEach { email -> launch {
                turns.acquire()
                val status = withContext(Dispatchers.IO) {
                    try {
                        val quota = CloudDrive.authed(context, email) { CloudDrive.quota(it, email) }
                        AccountStatus(loading = false, usage = quota.usage, limit = quota.limit,
                            usable = quota.usable)
                    } catch (e: CloudAuthRequired) {
                        AccountStatus(loading = false, needsAuth = true)
                    } catch (e: Exception) {
                        AccountStatus(loading = false, error = e.message ?: e.javaClass.simpleName)
                    }
                }
                turns.release()
                accountQuotas = accountQuotas + (email to status)
            } }
        }
    }
    LaunchedEffect(browserMode, cloudFolder, viewerItems == null) {
        if (browserMode == "雲端" && viewerItems == null) CloudDrive.warmUp(context)
    }
    LaunchedEffect(browserMode) {
        // Without accounts the tab offers its two ways to start instead.
        if (browserMode == "雲端" && !cloudFresh && !cloudLoading && connecting == null &&
            CloudDrive.accounts(context).isNotEmpty()) {
            if (cloudMedia.isEmpty()) withContext(Dispatchers.IO) { CloudListCache.load(context) }
                ?.let { (items, folders) -> cloudMedia = items; cloudFolders = folders }
            loadCloud()
        }
    }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { }
    fun startBackup(items: List<LocalMedia>) {
        val local = items.filter { !CloudDrive.isCloud(it) }.distinctBy { it.key }
        if (local.isEmpty()) { notice = "沒有可備份的本機檔案"; return }
        withAccounts {
            if (MainAccount.backupAccounts(context).isEmpty()) {
                notice = CloudBackupWorker.ONLY_MAIN
                return@withAccounts
            }
            // Make sure every account in the pool is connected before uploading.
            withContext(Dispatchers.IO) {
                CloudDrive.accounts(context).forEach { CloudDrive.tokenBlocking(context, it) }
            }
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(
                    Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            CloudBackupWorker.enqueue(context, local)
            selected = emptySet()
            notice = "已加入雲端備份：${local.size} 個" +
                if (TransferNetwork.waitingForWifi(context)) "，連上 Wi-Fi 後開始" else "（背景上傳，已備份的會略過）"
        }
    }
    /** Continues the saved queue; [quiet] = automatic, without network complaints. */
    fun resumeBackup(quiet: Boolean) {
        if (CloudDrive.accounts(context).isEmpty()) return
        withCloud {
            try {
                withContext(Dispatchers.IO) {
                    CloudDrive.accounts(context).forEach { CloudDrive.tokenBlocking(context, it) }
                }
            } catch (e: CloudAuthRequired) {
                throw e // asks to reconnect, then runs this again
            } catch (e: Exception) {
                if (!quiet) throw e // offline: the queued work waits for a network
            }
            CloudBackupWorker.resume(context)
            notice = "${if (TransferNetwork.waitingForWifi(context)) "連上 Wi-Fi 後" else ""}繼續未完成的備份：${CloudBackupWorker.pending(context)} 個"
        }
    }
    // Opening the app continues a backup that failed or is waiting for its next
    // try. One the user cancelled stays stopped (⋮ → 繼續未完成的備份).
    LaunchedEffect(Unit) {
        if (openedExternally) return@LaunchedEffect
        if (withContext(Dispatchers.IO) { CloudBackupWorker.stalled(context) }) resumeBackup(quiet = true)
        if (withContext(Dispatchers.IO) { CloudRestoreWorker.stalled(context) }) {
            CloudRestoreWorker.resume(context)
            notice = if (TransferNetwork.waitingForWifi(context)) "連上 Wi-Fi 後繼續未完成的下載" else "繼續未完成的下載"
        }
    }
    /** Looks for videos with identical content, in all of the cloud or on the whole phone. */
    fun findDuplicates(cloud: Boolean) {
        DuplicateRun.check?.takeIf { it.running }?.let {
            if (it.cloud == cloud) DuplicateRun.open = true
            else notice = "正在檢查${if (it.cloud) "雲端" else "本機"}重複影片，請等完成或取消後再試"
            return
        }
        fun start() {
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(
                    Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            DuplicateRun.start(context, cloud)
        }
        if (!cloud) start() else withAccounts {
            // Google's consent can only be asked for here, not in the background.
            withContext(Dispatchers.IO) {
                CloudDrive.accounts(context).forEach { CloudDrive.tokenBlocking(context, it) }
            }
            start()
        }
    }
    // A result from before Android closed the app.
    LaunchedEffect(Unit) {
        if (DuplicateRun.check == null && !openedExternally) DuplicateRun.load(context)?.let {
            if (DuplicateRun.check == null) DuplicateRun.check = it
        }
    }
    LaunchedEffect(DuplicateRun.check, DuplicateRun.check?.found) {
        val check = DuplicateRun.check?.takeIf { it.cloud && it.found != null } ?: return@LaunchedEffect
        val listing = check.listing
        if (listing != null) {
            cloudMedia = listing.items
            cloudFolders = listing.folders
        } else if (cloudMedia.isEmpty()) withContext(Dispatchers.IO) { CloudListCache.load(context) }
            ?.let { (items, folders) -> if (cloudMedia.isEmpty()) { cloudMedia = items; cloudFolders = folders } }
        check.listing = null
    }
    fun checkBackup(scopeName: String, items: List<LocalMedia>) {
        if (items.isEmpty()) { notice = "這裡沒有本機照片或影片"; return }
        notice = "正在比對雲端備份…"
        withAccounts {
            val listing = withContext(Dispatchers.IO) { CloudDrive.listAll(context) }
            // An account that cannot be read would make its backups look missing.
            listing.needAuth.firstOrNull()?.let { throw it }
            if (listing.errors.isNotEmpty())
                throw java.io.IOException("有帳號讀取失敗，無法檢查：${listing.errors.first()}")
            cloudMedia = listing.items
            cloudFolders = listing.folders
            val missing = withContext(Dispatchers.Default) {
                val index = BackupIndex.ofCloud(listing.items)
                items.filter { BackupIndex.local(it) !in index }
            }
            notice = "檢查完成：${items.size - missing.size} / ${items.size} 個已備份"
            backupCheck = Triple(scopeName, items.size, missing)
        }
    }
    fun startRestore(items: List<LocalMedia>) {
        if (items.isEmpty()) { notice = "沒有可下載的雲端檔案"; return }
        withAccounts {
            withContext(Dispatchers.IO) {
                items.forEach { CloudDrive.tokenFor(context, it) }
            }
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(
                    Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            CloudRestoreWorker.enqueue(context, items)
            selected = emptySet()
            notice = "已加入下載：${items.size} 個" +
                if (TransferNetwork.waitingForWifi(context)) "，連上 Wi-Fi 後開始" else "（背景下載回原資料夾，本機已有的會略過）"
        }
    }
    // Background upload progress: shown in the cloud tab, final result as a notice once.
    val backupInfos by remember(context) {
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(CloudBackupWorker.WORK_NAME)
    }.collectAsState(initial = emptyList())
    val backupInfo = backupInfos.lastOrNull()
    val restoreInfos by remember(context) {
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(CloudRestoreWorker.WORK_NAME)
    }.collectAsState(initial = emptyList())
    val restoreInfo = restoreInfos.lastOrNull()
    /** Text + fraction (-1 = indeterminate) for the in-app transfer bar; null when idle. */
    fun transferLine(info: WorkInfo?, verb: String): Pair<String, Float>? {
        if (info == null) return null
        return when (info.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED ->
                if (wifiOnly && TransferNetwork.waitingForWifi(context)) "$verb 等待 Wi-Fi…" to -1f
                else if (info.runAttemptCount > 0) "$verb 中斷，稍後會自動接續…" to -1f else "$verb 等待網路或系統排程…" to -1f
            WorkInfo.State.RUNNING -> {
                val p = info.progress
                val total = p.getInt(CloudBackupWorker.TOTAL, 0)
                val percent = p.getInt(CloudBackupWorker.PERCENT, 0)
                if (total == 0) "$verb 準備中…" to -1f
                else "$verb ${p.getInt(CloudBackupWorker.DONE, 0) + 1}/$total · $percent% · " +
                    p.getString(CloudBackupWorker.CURRENT).orEmpty() to percent / 100f
            }
            else -> null
        }
    }
    /**
     * Moves Drive folder [source] with everything in it into [parent] ("" = top
     * level), or renames it when [destination] is another name in the same place.
     */
    fun moveCloudFolder(source: String, parent: String,
                        destination: String =
                            FolderNavigation.normalize("$parent/${source.substringAfterLast('/')}")) {
        val renaming = FolderNavigation.parent(destination) == FolderNavigation.parent(source)
        val verb = if (renaming) "改名" else "移動"
        when {
            destination == source -> {
                notice = if (renaming) "資料夾名稱或位置沒有改變" else "資料夾已經在這個位置"; return
            }
            FolderNavigation.isInside(parent, source) && parent.isNotEmpty() -> {
                notice = "不能把資料夾移到它自己裡面"; return
            }
            // A running upload already chose its Drive folders and would follow the old one.
            backupInfo?.state == WorkInfo.State.RUNNING -> {
                notice = "正在備份，請等備份完成或取消後再${verb}資料夾"; return
            }
            cloudWorkRunning() -> return
        }
        withAccounts {
            selected = emptySet()
            AppLog.folder(source); AppLog.folder(destination)
            var stopped = false
            val errors = mutableListOf<String>()
            withCloudWork(verb) {
                val accounts = CloudDrive.accounts(context)
                // The folder can be spread over accounts: all must be connected first.
                accounts.forEach { CloudDrive.tokenBlocking(context, it) }
                val folderName = source.substringAfterLast('/')
                for ((index, account) in accounts.withIndex()) {
                    if (cloudStop) { stopped = true; break }
                    // Drive moves a folder in one step, so the accounts are what is counted.
                    cloudWork = CloudWork(verb, index, accounts.size, "$folderName（逐一處理帳號）")
                    try {
                        errors += CloudDrive.authed(context, account) {
                            CloudDrive.moveFolder(it, account, source, destination) { done, total, name ->
                                cloudWork = CloudWork(verb, done, total, name)
                                if (cloudStop) stopped = true
                                !cloudStop
                            }
                        }
                    } catch (e: Exception) {
                        AppLog.e("Cloud", "${verb}雲端資料夾 ${AppLog.folder(source)} → ${AppLog.folder(destination)} 失敗（$account）", e)
                        errors += "$account：${e.message ?: e.javaClass.simpleName}"
                    }
                }
            }
            if (stopped) {
                notice = "已停止${verb}資料夾，再${verb}一次會接著處理剩下的"
                if (errors.isNotEmpty()) operationErrors = errors
            } else if (errors.isEmpty()) {
                if (FolderNavigation.isInside(cloudFolder, source))
                    cloudFolder = FolderNavigation.rebase(cloudFolder, source, destination)
                notice = if (renaming) "已將雲端資料夾改名為：${destination.substringAfterLast('/')}"
                    else "已移動雲端資料夾到：$destination"
            } else {
                notice = "資料夾沒有全部${verb}完成，再${verb}一次會接著處理剩下的"
                operationErrors = errors
            }
            loadCloud()
        }
    }
    /** Copies Drive folder [source] with everything in it into [parent] ("" = top level). */
    fun copyCloudFolder(source: String, parent: String) {
        if (parent.isNotEmpty() && FolderNavigation.isInside(parent, source)) {
            notice = "不能把資料夾複製到它自己裡面"; return
        }
        if (cloudWorkRunning()) return
        val plain = FolderNavigation.normalize("$parent/${source.substringAfterLast('/')}")
        val samePlace = plain == source
        // Next to the original the copy needs its own name; elsewhere a folder
        // with the same name is filled up with what it is missing.
        val destination = if (!samePlace) plain else {
            val siblings = FolderNavigation.children(
                cloudMedia.map { it.relativePath }, FolderNavigation.parent(source), cloudFolders)
            FolderNavigation.freeFolder(source, siblings.map { it.path }.toSet() + source)
        }
        val inside = cloudMedia.filter { FolderNavigation.isInside(it.relativePath, source) }
        withAccounts {
            selected = emptySet()
            val errors = mutableListOf<String>()
            val full = withCloudWork("複製") {
                val accounts = CloudDrive.accounts(context)
                accounts.forEach { CloudDrive.tokenBlocking(context, it) }
                val present = cloudMedia.filter { FolderNavigation.isInside(it.relativePath, destination) }
                    .map { Triple(FolderNavigation.normalize(it.relativePath), it.name, it.size) }.toSet()
                // Copies stay in their account, so each one needs room before anything starts.
                val missing = inside.filter {
                    Triple(FolderNavigation.rebase(it.relativePath, source, destination), it.name, it.size) !in present
                }.groupBy { it.cloudAccount ?: accounts.first() }
                missing.entries.firstOrNull { (account, files) ->
                    files.sumOf { it.size } >
                        CloudDrive.authed(context, account) { CloudDrive.quota(it, account) }.usable
                }?.let { (account, files) -> account to files.sumOf { it.size } }
            }
            if (cloudStop) { notice = "已停止複製資料夾，沒有複製任何檔案"; return@withAccounts }
            if (full != null) {
                notice = "空間不足，未複製：${full.first} 需要 ${readableSize(full.second)}（另保留 1 GB）"
                return@withAccounts
            }
            AppLog.folder(source); AppLog.folder(destination)
            notice = "複製雲端資料夾中：${source.substringAfterLast('/')}（${inside.size} 個檔案），完成前請不要關閉 App"
            var stopped = false
            withCloudWork("複製") {
                var started = 0
                for (account in CloudDrive.accounts(context)) {
                    if (cloudStop) { stopped = true; break }
                    try {
                        errors += CloudDrive.copyFolder(context, account, source, destination) { name ->
                            cloudWork = CloudWork("複製", started, maxOf(started + 1, inside.size), name)
                            started++
                            if (cloudStop) stopped = true
                            !cloudStop
                        }
                    } catch (e: Exception) {
                        AppLog.e("Cloud", "複製雲端資料夾 ${AppLog.folder(source)} → ${AppLog.folder(destination)} 失敗（$account）", e)
                        errors += "$account：${e.message ?: e.javaClass.simpleName}"
                    }
                }
            }
            if (stopped) {
                notice = if (samePlace) "已停止複製資料夾，已複製的留在：$destination"
                    else "已停止複製資料夾，再複製一次會略過已完成的"
                if (errors.isNotEmpty()) operationErrors = errors
            } else if (errors.isEmpty()) notice = "已複製雲端資料夾到：$destination"
            else {
                notice = if (samePlace) "資料夾沒有全部複製完成：$destination"
                    else "資料夾沒有全部複製完成，再複製一次會略過已完成的"
                operationErrors = errors
            }
            loadCloud()
        }
    }
    /** Downloads Drive folder [path]; folders without files are created on the phone too. */
    fun downloadCloudFolder(path: String) {
        val items = cloudMedia.filter { FolderNavigation.isInside(it.relativePath, path) }
        val folders = cloudFolders.filter { FolderNavigation.isInside(it, path) } + path
        scope.launch {
            val allowed = MediaOperations.hasAllFilesAccess()
            val failed = if (!allowed) emptyList() else withContext(Dispatchers.IO) {
                folders.filterNot { MediaOperations.createFolder(it) }
            }
            if (items.isNotEmpty()) startRestore(items)
            else notice = when {
                !allowed -> "這是空資料夾，要開啟「所有檔案存取權」才能在本機建立"
                failed.isEmpty() -> "已在本機建立空資料夾：$path"
                else -> "無法在本機建立資料夾：${failed.first()}"
            }
            if (failed.isNotEmpty()) AppLog.w("Files", "無法建立本機資料夾：${failed.joinToString { AppLog.folder(it) }}")
        }
    }
    val uploadLine = transferLine(backupInfo, "上傳")
    val downloadLine = transferLine(restoreInfo, "下載")
    LaunchedEffect(restoreInfo?.id, restoreInfo?.state, restoreInfo?.progress) {
        val info = restoreInfo ?: return@LaunchedEffect
        when (info.state) {
            WorkInfo.State.RUNNING -> {
                val p = info.progress
                val total = p.getInt(CloudBackupWorker.TOTAL, 0)
                if (total > 0) cloudStatus = "下載中 ${p.getInt(CloudBackupWorker.DONE, 0) + 1}/$total · " +
                    "${p.getInt(CloudBackupWorker.PERCENT, 0)}% · ${p.getString(CloudBackupWorker.CURRENT).orEmpty()}"
            }
            WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED -> {
                if (prefs.getString("cloud_restore_reported", null) != info.id.toString()) {
                    prefs.edit().putString("cloud_restore_reported", info.id.toString()).apply()
                    val out = info.outputData
                    val error = out.getString(CloudBackupWorker.ERROR).orEmpty()
                    notice = "下載回本機完成：${out.getInt(CloudBackupWorker.DONE, 0)} 個，" +
                        "本機已有略過 ${out.getInt(CloudBackupWorker.SKIPPED, 0)} 個" +
                        (out.getInt(CloudBackupWorker.FAILED, 0).takeIf { it > 0 }?.let { "，失敗 $it 個" } ?: "") +
                        (if (error.isNotBlank()) "\n$error" else "")
                    cloudStatus = "Google 雲端 · ${cloudMedia.size} 個備份"
                    refresh()
                }
            }
            else -> Unit
        }
    }
    LaunchedEffect(backupInfo?.id, backupInfo?.state, backupInfo?.progress) {
        val info = backupInfo ?: return@LaunchedEffect
        when (info.state) {
            WorkInfo.State.RUNNING -> {
                val p = info.progress
                val total = p.getInt(CloudBackupWorker.TOTAL, 0)
                if (total > 0) cloudStatus = "備份中 ${p.getInt(CloudBackupWorker.DONE, 0) + 1}/$total · " +
                    "${p.getInt(CloudBackupWorker.PERCENT, 0)}% · ${p.getString(CloudBackupWorker.CURRENT).orEmpty()}"
            }
            WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED -> {
                if (prefs.getString("cloud_backup_reported", null) != info.id.toString()) {
                    prefs.edit().putString("cloud_backup_reported", info.id.toString()).apply()
                    val out = info.outputData
                    val error = out.getString(CloudBackupWorker.ERROR).orEmpty()
                    notice = "雲端備份完成：上傳 ${out.getInt(CloudBackupWorker.DONE, 0)} 個，" +
                        "已存在略過 ${out.getInt(CloudBackupWorker.SKIPPED, 0)} 個" +
                        (out.getInt(CloudBackupWorker.FAILED, 0).takeIf { it > 0 }?.let { "，失敗 $it 個" } ?: "") +
                        (if (error.isNotBlank()) "\n$error" else "")
                    if (CloudDrive.accounts(context).isNotEmpty()) loadCloud()
                }
            }
            else -> Unit
        }
    }

    fun requestDelete(items: List<LocalMedia>) {
        if (items.isEmpty() || deleteQueue.isNotEmpty() || activeDelete.isNotEmpty()) return
        // Android's MediaStore permission sheet is the only confirmation.
        // Do not show an additional in-app delete confirmation dialog.
        deleteQueue = items.distinctBy { it.key }
    }

    val deleteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val justRequested = activeDelete
        if (result.resultCode == Activity.RESULT_OK) {
            scope.launch {
                delay(350)
                val current = MediaLibrary.load(context)
                val surviving = current.map { it.key }.toSet()
                val confirmedDeleted = justRequested.filter { it.key !in surviving }
                gallery = current
                selected = selected - confirmedDeleted.map { it.key }.toSet()
                val deletedKeys = confirmedDeleted.map { it.key }.toSet()
                persistFavorites(favorites - deletedKeys)
                if (deletedKeys.isNotEmpty()) {
                    playedVideos = playedVideos - deletedKeys
                    val historyEditor = prefs.edit().putStringSet("played_video_keys", playedVideos)
                    deletedKeys.forEach { historyEditor.remove("resume_position_${it}") }
                    val previousLast = lastPlayedVideoKey
                    if (previousLast != null && previousLast in deletedKeys) {
                        lastPlayedVideoKey = null
                        historyEditor.remove("last_played_video_key")
                    }
                    historyEditor.apply()
                }
                viewerItems = viewerItems?.filter { it.key !in deletedKeys }
                    ?.takeIf { it.isNotEmpty() }
                viewerIndex = viewerIndex.coerceIn(0, (viewerItems?.size ?: 1) - 1)
                if (deleteQueue.isEmpty()) folderToTidy?.let { path ->
                    folderToTidy = null
                    val removed = withContext(Dispatchers.IO) { MediaOperations.removeEmptyDirs(path) }
                    AppLog.i("Files", "刪除資料夾 ${AppLog.folder(path)}：移除 $removed 個空資料夾")
                }
                val failed = justRequested.size - confirmedDeleted.size
                notice = "確認刪除 ${confirmedDeleted.size} 個${if (failed > 0) "，另 $failed 個未能確認刪除" else ""}"
                if (failed > 0) deleteQueue = emptyList()
                activeDelete = emptyList()
            }
        } else {
            deleteQueue = emptyList()
            activeDelete = emptyList()
            folderToTidy = null
            notice = "已取消刪除，所有原始檔案保留"
        }
    }
    // Use MediaStore's native authorization, including when MANAGE_MEDIA was granted.
    // Android's approval can cover up to 100 items per request.
    LaunchedEffect(deleteQueue, activeDelete) {
        if (deleteQueue.isNotEmpty() && activeDelete.isEmpty()) {
            val batch = deleteQueue.take(100)
            activeDelete = batch
            deleteQueue = deleteQueue.drop(batch.size)
            try {
                val request = MediaStore.createDeleteRequest(context.contentResolver,
                    batch.map { it.uri })
                deleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            } catch (e: Exception) {
                notice = "無法要求刪除權限：${e.message ?: "請檢查系統設定"}"
                deleteQueue = emptyList()
                activeDelete = emptyList()
            }
        }
    }

    // Request temporary write access to the original URIs. Native relocation
    // avoids allocating a second copy of a large video before deleting it.
    val moveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { response ->
        val batch = activeMove
        if (response.resultCode == Activity.RESULT_OK) {
            scope.launch {
                val outcome = MediaOperations.move(context, batch, moveTarget)
                movedCount += outcome.moved.size
                moveErrors = moveErrors + outcome.failures
                selected = selected - outcome.moved.map { it.key }.toSet()
                gallery = MediaLibrary.load(context)
                activeMove = emptyList()
                if (moveQueue.isEmpty()) {
                    notice = "移動完成：成功 $movedCount 個，失敗 ${moveErrors.size} 個"
                    if (moveErrors.isNotEmpty()) operationErrors = moveErrors
                }
            }
        } else {
            val skipped = batch.size + moveQueue.size
            moveQueue = emptyList()
            activeMove = emptyList()
            notice = "已取消移動（尚未處理 $skipped 個），原始檔案保留"
        }
    }
    LaunchedEffect(moveQueue, activeMove) {
        if (moveQueue.isNotEmpty() && activeMove.isEmpty()) {
            val batch = moveQueue.take(100)
            activeMove = batch
            moveQueue = moveQueue.drop(batch.size)
            try {
                val request = MediaStore.createWriteRequest(
                    context.contentResolver, batch.map { it.uri })
                moveLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
            } catch (e: Exception) {
                moveErrors = moveErrors + "Android 寫入授權失敗：${e.message ?: e.javaClass.simpleName}"
                operationErrors = moveErrors
                notice = "移動失敗，請檢查媒體管理權限"
                activeMove = emptyList()
                moveQueue = emptyList()
            }
        }
    }

    val inViewer = viewerItems?.getOrNull(viewerIndex)
    BackHandler(inViewer != null) { closeViewer() }
    // The list is not on screen to show it: say it here, not after coming back.
    LaunchedEffect(notice, inViewer != null) {
        if (inViewer != null && notice.isNotBlank()) {
            if (!notice.startsWith("本機離線播放"))
                android.widget.Toast.makeText(context, notice, android.widget.Toast.LENGTH_LONG).show()
            notice = ""
        }
    }
    BackHandler(inViewer == null && browserMode == "雲端" && cloudFolder.isNotBlank()) {
        backSteps++
        cloudFolder = FolderNavigation.parent(cloudFolder)
        selected = emptySet()
    }
    BackHandler(inViewer == null && browserMode == "資料夾" && folder.isNotBlank()) {
        backSteps++
        folder = FolderNavigation.parent(folder)
        prefs.edit().putString("gallery_folder", folder).apply()
        selected = emptySet()
    }
    // Warm the caches with the items a vertical swipe can reach next, after the
    // current one had a moment to start. Leaving or moving on cancels it.
    var viewerDirection by remember { mutableIntStateOf(1) }
    // Cloud videos whose start is on the phone: their player can be set up ahead.
    val startStored = remember { mutableStateMapOf<String, Boolean>() }
    LaunchedEffect(viewerItems, viewerIndex) {
        val items = viewerItems ?: return@LaunchedEffect
        val metered = context.getSystemService(android.net.ConnectivityManager::class.java)
            ?.isActiveNetworkMetered != false
        val neighbors = PlayerMath.preloadOrder(viewerIndex, viewerDirection, metered)
            .mapNotNull { items.getOrNull(it) }.filter { CloudDrive.isCloud(it) }
        val current = items.getOrNull(viewerIndex)?.takeIf { CloudDrive.isCloud(it) && it.isVideo }
        if (neighbors.isEmpty() && current == null) return@LaunchedEffect
        val opened = android.os.SystemClock.elapsedRealtime()
        delay(300)
        withContext(Dispatchers.IO) {
            // The video on screen gets the whole connection until it has a reserve.
            fun mayLoad() = isActive && CloudImages.appVisible && !CloudImages.playerBusy
            suspend fun waitForTurn() {
                while (isActive && !mayLoad()) delay(if (CloudImages.appVisible) 200L else 2_000L)
            }
            suspend fun loadNeighbors(items: List<LocalMedia>, seconds: Int) {
                for (item in items) {
                    do {
                        waitForTurn()
                        if (!isActive) return
                        val complete = runCatching { CloudImages.prefetch(context, item, seconds) { mayLoad() } }
                            .onFailure { AppLog.w("Prefetch", "預先載入失敗：${AppLog.file(item.name)}：${it.message}") }
                            .getOrDefault(true)
                    } while (!complete)
                    startStored[item.key] = true
                }
            }
            var storeFailures = 0
            // One round over the playing video; true when nothing is left to store.
            suspend fun storeCurrent(): Boolean {
                if (current == null) return true
                waitForTurn()
                if (!isActive) return true
                return runCatching { CloudDrive.storeVideo(context, current) { mayLoad() } }
                    .onFailure { AppLog.w("Prefetch", "邊播邊存失敗：${AppLog.file(current.name)}：${it.message}") }
                    .getOrElse { ++storeFailures >= 3 }
            }
            // A token may take Google seconds: have it before the swipe.
            neighbors.forEach { runCatching { CloudDrive.tokenFor(context, it) } }
            // First what the neighbours need to start at once. Then, if this video is
            // really being watched, the rest of it, and a longer piece of the others.
            loadNeighbors(neighbors, 5)
            delay((opened + 5_000L - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            var stored = storeCurrent()
            loadNeighbors(neighbors.filter { kotlin.math.abs(items.indexOf(it) - viewerIndex) == 1 }, 25)
            while (isActive && !stored) {
                delay(2_000)
                stored = storeCurrent()
            }
        }
    }
    if (inViewer != null) {
        val viewing = viewerItems.orEmpty()
        // The items lie above each other; the picture follows the finger. The previous and
        // next one are already set up, so that they start as soon as they are swiped to.
        val pager = rememberPagerState(initialPage = viewerIndex) { viewing.size }
        val settling = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
        fun settle() {
            settling[0]?.cancel()
            settling[0] = scope.launch {
                pager.animateScrollToPage(viewerIndex, animationSpec = tween(260, easing = LinearOutSlowInEasing))
            }
        }
        // Also after deleting an item, or when another video is opened from outside.
        LaunchedEffect(viewerIndex, viewing.size) {
            if (settling[0]?.isActive != true && (pager.currentPage != viewerIndex ||
                    pager.currentPageOffsetFraction != 0f)) pager.scrollToPage(viewerIndex)
        }
        // Setting up a player takes the UI thread a moment: only while nothing moves.
        var resting by remember { mutableStateOf(false) }
        LaunchedEffect(pager) {
            snapshotFlow { pager.currentPageOffsetFraction == 0f && pager.currentPage == viewerIndex }
                .collectLatest { still ->
                    if (still) delay(350)
                    resting = still
                }
        }
        var settledKey by remember { mutableStateOf<String?>(null) }
        VerticalPager(
            state = pager,
            modifier = Modifier.fillMaxSize().clipToBounds(),
            beyondViewportPageCount = 1,
            userScrollEnabled = false, // the viewer tells seeking, zooming and changing apart
            key = { index -> viewing.getOrNull(index)?.key ?: index }
        ) { index ->
            val displayed = viewing.getOrNull(index)
            if (displayed != null) {
                ViewerScreen(
                    media = displayed,
                    active = index == viewerIndex,
                    mayPrepare = resting && settledKey == viewing.getOrNull(viewerIndex)?.key && (!CloudDrive.isCloud(displayed) || displayed.key in startStored),
                    onBack = { closeViewer() },
                    onDrag = { pixels ->
                        settling[0]?.cancel()
                        pager.dispatchRawDelta(-pixels)
                    },
                    onDragEnd = { settle() },
                    onSettled = { settledKey = displayed.key },
                    // Works while the last change is still sliding: quick swipes add up.
                    onChange = { step ->
                        val next = (viewerIndex + step).coerceIn(0, viewing.lastIndex)
                        if (next != viewerIndex) {
                            viewerDirection = step
                            viewerIndex = next
                            prefs.edit().putString("pending_gallery_focus_key", viewing[next].key).apply()
                            settle()
                            true
                        } else false
                    },
                    onRepairMp4 = {
                        if (CloudDrive.isCloud(displayed)) notice = "雲端備份無法修復，請對本機原檔操作"
                        else showRepairPrompt = displayed
                    },
                    // Cloud backups always start from the beginning; local videos resume.
                    resumePositionMs = prefs.getLong("resume_position_${displayed.key}", 0L)
                        .takeUnless { CloudDrive.isCloud(displayed) } ?: 0L,
                    onVideoStarted = {
                        // Update on real playback (also when switching videos by swiping).
                        // Keep the glow pointing to the most recently played video.
                        if (lastPlayedVideoKey != displayed.key) {
                            lastPlayedVideoKey = displayed.key
                            prefs.edit().putString("last_played_video_key", displayed.key).apply()
                        }
                        // Remember it as this folder's last video, for re-entering the folder.
                        prefs.edit().putString(
                            FolderMemory.key(displayed.relativePath, CloudDrive.isCloud(displayed)),
                            displayed.key).apply()
                        if (displayed.key !in playedVideos) {
                            val updated = playedVideos + displayed.key
                            playedVideos = updated
                            prefs.edit().putStringSet("played_video_keys", updated).apply()
                        }
                    },
                    onPlaybackProgress = { positionMs, durationMs ->
                        if (!CloudDrive.isCloud(displayed)) {
                            val key = "resume_position_${displayed.key}"
                            val position = PlayerMath.resumePosition(positionMs, durationMs)
                            // Finished videos need no entry: this file is rewritten as a whole.
                            if (position > 0L) prefs.edit().putLong(key, position).apply()
                            else if (prefs.contains(key)) prefs.edit().remove(key).apply()
                        }
                    },
                    onPlaybackSettings = { showSettings = true },
                    progressScale = progressSize, progressOpacity = progressOpacity,
                    progressHideDelaySeconds = progressHideDelay,
                    progressBottomOffsetDp = progressBottomOffset,
                    showPlayPauseButton = showPlayButton,
                    isExternalVideo = openedExternally
                )
            }
        }
    } else {
        GalleryScreen(
            allMedia = gallery, visibleMedia = visible,
            loading = loading, hasPermission = hasLibraryPermission(activity),
            notice = notice, onNoticeShown = { notice = "" }, backSteps = backSteps,
            browserMode = browserMode, typeFilter = typeFilter,
            folder = folder, search = search, sort = sort, listMode = listMode,
            selected = selected, favorites = favorites,
            favoriteFolders = favoriteFolders, playedVideos = playedVideos,
            lastPlayedVideoKey = lastPlayedVideoKey,
            focusOnReturnKey = focusOnReturn,
            onReturnFocusHandled = {
                focusOnReturn = null
                prefs.edit().remove("pending_gallery_focus_key").apply()
            },
            onRequestPermission = { permissionsLauncher.launch(requiredPermissions()) },
            onRefresh = { refresh() },
            cloudStatus = cloudStatus,
            cloudLoading = cloudLoading,
            onCloudConnect = { loadCloud() },
            transferLines = listOfNotNull(uploadLine?.let { Triple("上傳", it.first, it.second) },
                downloadLine?.let { Triple("下載", it.first, it.second) },
                cloudWork?.let { Triple("雲端${it.kind}", it.text(cloudStop), it.fraction) },
                DuplicateRun.check?.takeIf { !DuplicateRun.open }?.let { check ->
                    val found = check.found
                    Triple("檢查重複", when {
                        check.error != null -> "重複影片檢查失敗，點這裡查看"
                        found == null -> "檢查${if (check.cloud) "雲端" else "本機"}重複影片 · ${check.step}" +
                            if (check.progress >= 0f) " ${(check.progress * 100).toInt()}%" else ""
                        found.isEmpty() -> "檢查完成，沒有重複的影片"
                        else -> "找到 ${found.size} 組重複影片，點這裡查看"
                    }, if (check.running) check.progress else 1f)
                }),
            onTransferClick = { kind -> if (kind == "檢查重複") DuplicateRun.open = true },
            onCancelTransfer = cancel@{ kind ->
                if (kind == "檢查重複") {
                    if (DuplicateRun.check?.running == true) notice = "已取消檢查重複影片"
                    DuplicateRun.close(context)
                    return@cancel
                }
                if (kind.startsWith("雲端")) {
                    AppLog.i("Cloud", "使用者停止$kind")
                    cloudStop = true
                    return@cancel
                }
                if (kind == "上傳") CloudBackupWorker.cancel(context) else CloudRestoreWorker.cancel(context)
                AppLog.i("Cloud", "使用者取消$kind")
                notice = "已取消$kind（已完成的檔案保留）"
            },
            unfinishedBackups = if (backupInfo?.state == WorkInfo.State.RUNNING) 0 else
                remember(backupInfo?.id, backupInfo?.state) { CloudBackupWorker.pending(context) },
            cloudAccountCount = cloudAccountCount,
            onImportMain = { chooseMain(import = true) },
            onCloudAccounts = { showCloudAccounts = true; loadAccountQuotas() },
            cloudAll = cloudMedia,
            cloudFolders = cloudFolders,
            onCreateCloudFolder = { createCloudFolder(it) },
            cloudFolder = cloudFolder,
            onCloudFolder = { cloudFolder = FolderNavigation.normalize(it); selected = emptySet() },
            onFolderAction = { path, kind ->
                fun inside(item: LocalMedia): Boolean {
                    val p = FolderNavigation.normalize(item.relativePath)
                    return p == path || p.startsWith("$path/")
                }
                when {
                    kind == "備份" -> startBackup(gallery.filter(::inside))
                    kind == "下載" -> downloadCloudFolder(path)
                    kind == "改名" -> cloudFolderRename = path
                    kind == "移動" || kind == "複製" -> cloudFolderMove = kind to path
                    // Its next uploads would land in the deleted folder and vanish with it.
                    browserMode == "雲端" && backupInfo?.state == WorkInfo.State.RUNNING ->
                        notice = "正在備份，請等備份完成或取消後再刪除資料夾"
                    browserMode == "雲端" -> {
                        cloudTrashFolder = path
                        cloudTrashItems = cloudMedia.filter(::inside)
                    }
                    else -> {
                        val items = gallery.filter(::inside)
                        if (items.isEmpty()) notice = "資料夾裡沒有照片或影片"
                        // With media-management access Android deletes without its own
                        // prompt, so a whole folder gets one summary check here first.
                        else if (Build.VERSION.SDK_INT >= 31 && MediaStore.canManageMedia(context))
                            folderDeleteRequest = path to items
                        else { folderToTidy = path; requestDelete(items) }
                    }
                }
            },
            onMode = {
                browserMode = it
                folder = ""
                prefs.edit().putString("gallery_mode", it)
                    .putString("gallery_folder", "").apply()
            },
            onType = {
                typeFilter = it
                prefs.edit().putString("gallery_type", it).apply()
            },
            onFolder = {
                folder = FolderNavigation.normalize(it)
                prefs.edit().putString("gallery_folder", folder).apply()
                selected = emptySet()
            },
            onFavoriteFolder = { key ->
                persistFavoriteFolders(if (key in favoriteFolders) favoriteFolders - key
                    else favoriteFolders + key)
            },
            onSearch = { search = it; prefs.edit().putString("search", it).apply() },
            onSort = { sort = it; prefs.edit().putString("sort", it).apply() },
            onListMode = { listMode = !listMode; prefs.edit().putBoolean("list", listMode).apply() },
            onOpen = { entry ->
                prefs.edit().putString("pending_gallery_focus_key", entry.key).apply()
                viewerItems = visible
                viewerIndex = visible.indexOfFirst { it.key == entry.key }.coerceAtLeast(0)
            },
            onSelect = { entry ->
                selected = GallerySelection.toggle(selected, entry.key)
            },
            onFavoriteSelection = {
                if (selected.isNotEmpty()) {
                    val allSelectedFavorited = selected.all { it in favorites }
                    persistFavorites(if (allSelectedFavorited) favorites - selected
                        else favorites + selected)
                }
            },
            onClearSelection = { selected = emptySet() },
            onSelectAll = { shown -> selected = GallerySelection.toggleAll(selected, shown.map { it.key }) },
            onFileAction = { kind ->
                if (kind == "檢查重複") { findDuplicates(browserMode == "雲端"); return@GalleryScreen }
                if (kind == "繼續備份") { resumeBackup(quiet = false); return@GalleryScreen }
                if (browserMode == "雲端") {
                    // Cloud items: download back to the device, or delete (to Drive's trash).
                    val chosen = cloudMedia.filter { it.key in selected }
                    when (kind) {
                        "刪除" -> cloudTrashItems = chosen
                        "下載" -> startRestore(chosen)
                        "複製", "移動" -> if (chosen.isNotEmpty()) cloudTransfer = kind to chosen
                        else -> notice = "雲端備份不支援${kind}"
                    }
                    return@GalleryScreen
                }
                when (kind) {
                    "備份" -> { startBackup(gallery.filter { it.key in selected }); return@GalleryScreen }
                    "檢查備份" -> {
                        if (browserMode == "資料夾") checkBackup(folder.ifBlank { "全部資料夾" },
                            gallery.filter { FolderNavigation.isInside(it.relativePath, folder) })
                        else checkBackup("目前列表", visible)
                        return@GalleryScreen
                    }
                    "備份列表" -> { startBackup(visible); return@GalleryScreen }
                }
                operation = kind
                operationItems = gallery.filter { it.key in selected }
                if (kind == "刪除") requestDelete(operationItems)
                else showFolderPicker = true
            },
            onOpenSettings = { showSettings = true }
        )
    }

    if (showFolderPicker) {
        FolderDestinationDialog(
            folders = MediaLibrary.folders(gallery),
            operation = operation,
            entries = operationItems,
            onDismiss = { showFolderPicker = false },
            onApply = { target ->
                showFolderPicker = false
                val source = operationItems
                if (MediaOperations.hasAllFilesAccess() &&
                    source.any { !MediaOperations.isNativeFolder(target, it.isVideo) }) {
                    // Outside Android's media folders: plain file move/copy (all-files access).
                    scope.launch {
                        notice = "${operation}中：${source.size} 個檔案"
                        val (ok, failures) = MediaOperations.fileTransfer(
                            context, source, target, move = operation == "移動")
                        notice = "${operation}完成：成功 $ok 個，失敗 ${failures.size} 個"
                        if (failures.isNotEmpty()) operationErrors = failures
                        selected = emptySet()
                        refresh()
                    }
                } else if (operation == "移動") {
                    moveTarget = target
                    movedCount = 0
                    moveErrors = emptyList()
                    activeMove = emptyList()
                    moveQueue = source.distinctBy { it.key }
                    notice = "準備移動 ${source.size} 個檔案"
                } else {
                    scope.launch {
                        notice = "複製中：${source.size} 個檔案"
                        val result = MediaOperations.copy(context, source, target)
                        notice = "複製完成：成功 ${result.copied.size} 個，失敗 ${result.failures.size} 個"
                        if (result.failures.isNotEmpty()) operationErrors = result.failures
                        selected = selected - result.copied.map { it.source.key }.toSet()
                        refresh()
                    }
                }
            }
        )
    }


    cloudFolderRename?.let { source ->
        var name by remember(source) { mutableStateOf(source.substringAfterLast('/')) }
        val target = FolderNavigation.renamed(source, name)
        val exists = target != null && target != source && (target in cloudFolders ||
            cloudMedia.any { FolderNavigation.isInside(it.relativePath, target) })
        AlertDialog(
            onDismissRequest = { cloudFolderRename = null },
            title = { Text("資料夾改名") },
            text = {
                Column {
                    OutlinedTextField(value = name, onValueChange = { name = it },
                        singleLine = true, label = { Text("資料夾名稱") })
                    val hint = when {
                        exists -> "這裡已有「${target?.substringAfterLast('/')}」，兩個資料夾的內容會合併。"
                        target != null && target.substringAfterLast('/') != name.trim() ->
                            "部分符號手機不支援，會存成「${target.substringAfterLast('/')}」。"
                        else -> null
                    }
                    if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = {
                TextButton(enabled = target != null && target != source, onClick = {
                    cloudFolderRename = null
                    if (target != null) moveCloudFolder(source, FolderNavigation.parent(source), target)
                }) { Text(if (exists) "合併" else "改名") }
            },
            dismissButton = { TextButton(onClick = { cloudFolderRename = null }) { Text("取消") } }
        )
    }

    cloudFolderMove?.let { (kind, source) ->
        FolderDestinationDialog(
            folders = (cloudFolders + cloudMedia.map { FolderNavigation.normalize(it.relativePath) })
                .filter { it.isNotEmpty() && !FolderNavigation.isInside(it, source) },
            operation = kind,
            entries = emptyList(),
            cloud = true,
            movedFolder = source,
            onDismiss = { cloudFolderMove = null },
            onApply = { target ->
                cloudFolderMove = null
                if (kind == "複製") copyCloudFolder(source, target) else moveCloudFolder(source, target)
            }
        )
    }

    cloudTransfer?.let { (kind, items) ->
        FolderDestinationDialog(
            folders = (cloudFolders + cloudMedia.map { FolderNavigation.normalize(it.relativePath) })
                .filter { it.isNotEmpty() },
            operation = kind,
            entries = items,
            cloud = true,
            onDismiss = { cloudTransfer = null },
            onApply = { target ->
                cloudTransfer = null
                transferInCloud(kind, items, target)
            }
        )
    }

    // Hidden while one of its videos is playing; comes back afterwards.
    DuplicateRun.check?.takeIf { DuplicateRun.open && inViewer == null }?.let { check ->
        val source = if (check.cloud) cloudMedia else gallery
        DuplicatesDialog(
            check = check,
            existing = remember(source) { source.map { it.key }.toSet() },
            onPlay = { item -> viewerItems = listOf(item); viewerIndex = 0 },
            onDelete = { items -> if (check.cloud) cloudTrashItems = items else requestDelete(items) },
            onCancel = { DuplicateRun.close(context); notice = "已取消檢查重複影片" },
            onDismiss = { if (check.running) DuplicateRun.open = false else DuplicateRun.close(context) }
        )
    }

    backupCheck?.let { (scopeName, total, missing) ->
        AlertDialog(
            onDismissRequest = { backupCheck = null },
            title = { Text(if (missing.isEmpty()) "都已備份" else "還有 ${missing.size} 個沒有備份") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("檢查範圍：$scopeName\n共 $total 個，已備份 ${total - missing.size} 個" +
                        if (missing.isEmpty()) "。" else
                            "，缺少 ${missing.size} 個（${readableSize(missing.sumOf { it.size })}）。")
                    if (missing.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(missing.take(20).joinToString("\n") { it.relativePath + it.name } +
                            if (missing.size > 20) "\n…另有 ${missing.size - 20} 個" else "",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    backupCheck = null
                    if (missing.isNotEmpty()) startBackup(missing)
                }) { Text(if (missing.isEmpty()) "關閉" else "備份缺少的檔案") }
            },
            dismissButton = {
                if (missing.isNotEmpty()) TextButton(onClick = { backupCheck = null }) { Text("取消") }
            }
        )
    }

    if (showCloudAccounts) {
        CloudAccountsDialog(
            accounts = remember(accountsVersion, cloudAccountCount) { CloudDrive.accounts(context) },
            mainAccount = mainAccount,
            mainStatus = mainStatus,
            mainProblem = mainProblem != null,
            onChooseMain = { chooseMain(import = false) },
            onFixMain = { mainAccount?.let { useMainAccount(it) } },
            onClearMain = {
                MainAccount.clear(context)
                mainProblem = null
                mainSavedAt = 0L
                tell("已取消主帳號，之前存到雲端的設定會保留")
            },
            statuses = accountQuotas,
            onAdd = { addCloudAccount { loadAccountQuotas(); loadCloud() } },
            onMove = { email, step ->
                val list = CloudDrive.accounts(context).toMutableList()
                val i = list.indexOf(email)
                val j = (i + step).coerceIn(0, list.lastIndex)
                if (i >= 0 && i != j) { list.add(j, list.removeAt(i)); CloudDrive.setAccounts(context, list) }
                accountsVersion++
            },
            backupCount = { email -> cloudMedia.count { it.cloudAccount == email } },
            onReorder = { order ->
                val current = CloudDrive.accounts(context)
                CloudDrive.setAccounts(context, order.filter { it in current } + (current - order.toSet()))
                accountsVersion++
            },
            onRemove = { email ->
                CloudDrive.removeAccount(context, email)
                cloudAccountCount = CloudDrive.accounts(context).size
                accountsVersion++
                cloudMedia = cloudMedia.filter { it.cloudAccount != email }
                // Folders holding files still show; empty ones return on the next reload.
                cloudFolders = emptySet()
                notice = "已從 My Player 移除帳號（雲端檔案保留）"
            },
            onReconnect = { email ->
                withCloud {
                    withContext(Dispatchers.IO) { CloudDrive.tokenBlocking(context, email, forceRefresh = true) }
                    loadAccountQuotas()
                    loadCloud()
                }
            },
            onDismiss = { showCloudAccounts = false },
            onRefresh = { accountsVersion++; loadAccountQuotas() }
        )
    }

    folderDeleteRequest?.let { (path, items) ->
        val bytes = items.sumOf { it.size }
        AlertDialog(
            onDismissRequest = { folderDeleteRequest = null },
            title = { Text("刪除整個「${path.substringAfterLast('/')}」？") },
            text = {
                Text("將刪除 $path 內（含子資料夾）的 ${items.size} 個照片與影片，共 ${readableSize(bytes)}。\n" +
                    "已開啟媒體管理權限，Android 不會再次詢問。照片與影片以外的檔案不會被刪除；" +
                    "清空後的空資料夾會一併移除。")
            },
            confirmButton = {
                TextButton(onClick = {
                    folderDeleteRequest = null
                    folderToTidy = path
                    AppLog.i("Files", "刪除整個資料夾 ${AppLog.folder(path)}：${items.size} 個，$bytes bytes")
                    requestDelete(items)
                }) { Text("刪除", color = Color(0xFFFFA4A9)) }
            },
            dismissButton = { TextButton(onClick = { folderDeleteRequest = null }) { Text("取消") } }
        )
    }

    if (cloudTrashItems.isNotEmpty() || cloudTrashFolder != null) {
        val items = cloudTrashItems
        AlertDialog(
            onDismissRequest = { cloudTrashItems = emptyList(); cloudTrashFolder = null },
            title = { Text(if (items.isEmpty()) "刪除空的雲端資料夾「${cloudTrashFolder.orEmpty().substringAfterLast('/')}」？"
                else "從 Google 雲端刪除 ${items.size} 個備份？") },
            text = { Text("檔案會移到 Google 雲端硬碟的垃圾桶，30 天內可在雲端硬碟還原。本機原檔不受影響。") },
            confirmButton = {
                TextButton(onClick = {
                    cloudTrashItems = emptyList()
                    val trashFolder = cloudTrashFolder
                    cloudTrashFolder = null
                    if (!cloudWorkRunning()) withCloud {
                        var removed = 0
                        var stopped = false
                        val errors = mutableListOf<String>()
                        var folderKept = false
                        withCloudWork("刪除") {
                            // Tokens first (outside runCatching) so consent can be asked.
                            val tokens = (items.mapNotNull { it.cloudAccount } +
                                CloudDrive.accounts(context)).distinct()
                                .associateWith { CloudDrive.tokenBlocking(context, it) }
                            // "Empty" may be out of date (another phone, an account that could
                            // not be read): look again before removing the folder.
                            if (items.isEmpty() && trashFolder != null) {
                                val now = CloudDrive.listAll(context)
                                if (now.needAuth.isNotEmpty() || now.errors.isNotEmpty() || now.items.any {
                                        "${FolderNavigation.normalize(it.relativePath)}/".startsWith("$trashFolder/") })
                                    throw java.io.IOException("無法確認資料夾是空的，未刪除，請重新整理後再試")
                            }
                            for ((index, item) in items.withIndex()) {
                                if (cloudStop) { stopped = true; break }
                                cloudWork = CloudWork("刪除", index, items.size, item.name)
                                runCatching {
                                    CloudDrive.authed(context, item.cloudAccount ?: CloudDrive.accounts(context).first()) {
                                        CloudDrive.trash(it, item)
                                    }
                                }
                                    .onSuccess { removed++ }
                                    .onFailure { errors += "${item.name}：${it.message}" }
                            }
                            if (trashFolder != null && errors.isEmpty() && !stopped) runCatching {
                                // The shown list may be old (another phone, a backup since then):
                                // the folder goes only when nothing else is in it.
                                val gone = items.map { it.key }.toSet()
                                val now = CloudDrive.listAll(context)
                                folderKept = now.unread.isNotEmpty() || now.items.any {
                                    it.key !in gone && FolderNavigation.isInside(it.relativePath, trashFolder)
                                }
                                if (!folderKept) tokens.keys.forEach { account ->
                                    CloudDrive.authed(context, account) { CloudDrive.trashFolder(it, trashFolder) }
                                }
                            }.onFailure { AppLog.w("Cloud", "雲端資料夾 ${AppLog.folder(trashFolder)} 移到垃圾桶失敗", it) }
                        }
                        selected = emptySet()
                        notice = (if (items.isEmpty()) "已刪除空的雲端資料夾" else "已從雲端刪除 $removed 個") +
                            (if (errors.isNotEmpty()) "，失敗 ${errors.size} 個" else "") +
                            (if (stopped) "，已停止，其餘 ${items.size - removed - errors.size} 個保留" else "") +
                            if (folderKept) "；資料夾裡還有其他檔案或無法確認，已保留" else ""
                        if (errors.isNotEmpty()) operationErrors = errors
                        loadCloud()
                    }
                }) { Text("刪除") }
            },
            dismissButton = {
                TextButton(onClick = { cloudTrashItems = emptyList(); cloudTrashFolder = null }) { Text("取消") }
            }
        )
    }

    if (operationErrors.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { operationErrors = emptyList() },
            title = { Text("檔案操作失敗原因") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("成功移動的檔案不會重新複製；失敗的原始檔案仍留在原處。")
                    Spacer(Modifier.height(8.dp))
                    Text(operationErrors.take(8).joinToString("\n\n"),
                        style = MaterialTheme.typography.bodySmall)
                    if (operationErrors.size > 8)
                        Text("另有 ${operationErrors.size - 8} 個錯誤")
                }
            },
            confirmButton = {
                TextButton(onClick = { operationErrors = emptyList() }) { Text("關閉") }
            }
        )
    }

    showRepairPrompt?.let { item ->
        AlertDialog(onDismissRequest = { showRepairPrompt = null },
            title = { Text("修復無法快轉的 MP4") },
            text = { Text("在 Movies/MyPlayer 建立重新封裝的影片副本，保留原始檔。適用於部分索引損壞的 MP4，不進行重新編碼。") },
            confirmButton = {
                TextButton(onClick = {
                    showRepairPrompt = null
                    scope.launch {
                        AppLog.file(item.name)
                        notice = "正在重新封裝：${item.name}"
                        try {
                            MediaOperations.repairMp4(context, item)
                            notice = "修復副本已存到 Movies/MyPlayer"
                            refresh()
                        } catch (e: Exception) {
                            notice = "重新封裝失敗：${e.message ?: "格式不支援"}"
                        }
                    }
                }) { Text("建立副本") }
            },
            dismissButton = {
                TextButton(onClick = { showRepairPrompt = null }) { Text("取消") }
            }
        )
    }

    if (showSettings) {
        SettingsScreen(
            size = progressSize, opacity = progressOpacity,
            hideDelaySeconds = progressHideDelay,
            bottomOffset = progressBottomOffset,
            playButton = showPlayButton,
            canManage = Build.VERSION.SDK_INT >= 31 && MediaStore.canManageMedia(context),
            cloudAccountCount = cloudAccountCount,
            onCopyLog = {
                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText(
                    "My Player 除錯紀錄", AppLog.report(context)))
                notice = "已複製除錯紀錄，可直接貼給開發者"
            },
            onClearLog = { AppLog.clear(); notice = "已清除除錯紀錄" },
            // Opens above the settings, so closing it returns there with unsaved changes kept.
            onCloudAccounts = { showCloudAccounts = true; loadAccountQuotas() },
            mainAccount = mainAccount,
            mainStatus = mainStatus,
            settingsFileStatus = remember(settingsFileVersion, resumed, notice) {
                val linked = prefs.getBoolean(SettingsFile.LINKED, false)
                when {
                    linked && SettingsFile.exists() -> "自動更新中 · 上次更新 " + java.text.SimpleDateFormat(
                        "M/d HH:mm", java.util.Locale.TAIWAN).format(java.util.Date(SettingsFile.file.lastModified()))
                    linked -> "自動更新已暫停：缺少「所有檔案」權限或設定檔"
                    else -> null
                }
            },
            wifiOnly = wifiOnly,
            onWifiOnly = { changeWifiOnly(it) },
            onExportSettings = { exportSettings() },
            onImportSettings = { importSettings() },
            onDismiss = { showSettings = false },
            onSave = { size, opacity, delay, offset, playBtn ->
                showPlayButton = playBtn
                progressBottomOffset = PlayerMath.progressBottomOffsetDp(offset)
                progressSize = PlayerMath.progressScale(size)
                progressOpacity = PlayerMath.progressOpacity(opacity)
                progressHideDelay = PlayerMath.progressHideDelaySeconds(delay)
                prefs.edit().putFloat("progress_size", progressSize)
                    .putFloat("progress_opacity", progressOpacity)
                    .putInt("progress_hide_delay_seconds", progressHideDelay)
                    .putFloat("progress_bottom_offset", progressBottomOffset)
                    .putBoolean("progress_play_button", showPlayButton)
                    .remove("progress_width").apply()
                showSettings = false
            },
            onRequestManage = {
                if (Build.VERSION.SDK_INT >= 31) {
                    runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA)) }
                        .onFailure { notice = "此裝置無法開啟媒體管理設定" }
                }
            }
        )
    }

    connecting?.let { text ->
        AlertDialog(
            onDismissRequest = { },
            title = { Text("連結備份帳號") },
            text = {
                Column {
                    Text("$text\n出現 Google 畫面時請按「允許」。")
                    androidx.compose.material3.LinearProgressIndicator(
                        Modifier.fillMaxWidth().padding(top = 16.dp))
                }
            },
            confirmButton = { }
        )
    }

    if (notConnected.isNotEmpty()) {
        fun leave() {
            notConnected = emptyList()
            quietLoad = true
            if (browserMode == "雲端") loadCloud() else browserMode = "雲端"
        }
        AlertDialog(
            onDismissRequest = { },
            title = { Text("${notConnected.size} 個帳號還沒連結") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text("帳號已經在清單裡。還沒登入這支手機的，請先登入 Google 帳號，再按「再試一次」。\n")
                    notConnected.forEach { (email, reason) -> Text("$email\n$reason\n", fontSize = 13.sp) }
                }
            },
            confirmButton = { TextButton(onClick = { connectAccounts() }) { Text("再試一次") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { leave() }) { Text("稍後") }
                    TextButton(onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_ADD_ACCOUNT)
                                .putExtra(Settings.EXTRA_ACCOUNT_TYPES, arrayOf("com.google")))
                        }.onFailure { tell("無法開啟登入畫面，請到手機的「設定 → 帳號」新增") }
                    }) { Text("登入帳號") }
                }
            }
        )
    }

    settingsImport?.let { offer ->
        val saved = offer.settings
        val usualPlace = offer.usualPlace
        AlertDialog(
            // Tapping beside it only postpones: 不要 has to be chosen.
            onDismissRequest = { settingsImport = null },
            title = { Text(if (offer.cloud != null) "主帳號裡有之前的設定，要還原嗎？" else if (usualPlace) "找到之前的設定，要還原嗎？" else "匯入這份設定？") },
            text = {
                Text((offer.cloud?.let { "$it\n\n" } ?: "") + "內含 ${saved.accounts.size} 個雲端帳號、${saved.favorites.size} 個收藏、" +
                    "${saved.favoriteFolders.size} 個收藏資料夾，以及播放器設定。\n\n" +
                    "帳號與收藏會加入現有的清單，播放器設定會被取代。" +
                    "這些 Google 帳號需已登入這支手機；部分帳號可能要再按一次允許。")
            },
            confirmButton = {
                TextButton(onClick = { settingsImport = null; applySettings(offer) }) { Text("還原") }
            },
            dismissButton = {
                Row {
                    if (usualPlace && showSettings) TextButton(onClick = {
                        settingsImport = null
                        pickSettingsFile()
                    }) { Text("選其他檔案") }
                    // Not offered on an empty phone, where it would only wipe the saved list.
                    if (offer.cloud != null && !offer.justAdded &&
                        (cloudAccountCount > 0 || favorites.isNotEmpty())) TextButton(onClick = {
                        settingsImport = null
                        MainAccount.set(context, offer.cloud, offer.md5)
                        resumed++
                        tell("已設為主帳號，雲端上的設定會換成這支手機的")
                    }) { Text("改存這支手機的") }
                    TextButton(onClick = {
                        settingsImport = null
                        if (!showSettings && offer.cloud == null) prefs.edit().putBoolean(SettingsFile.DECLINED, true).apply()
                    }) { Text(if (showSettings || offer.cloud != null) "取消" else "不要") }
                }
            }
        )
    }
}

