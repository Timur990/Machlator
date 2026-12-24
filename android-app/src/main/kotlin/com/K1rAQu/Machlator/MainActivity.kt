package com.K1rAQu.Machlator

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A game's screen. What is on it is [GameHome]'s, the settings are [GameSettingsList]'s and kept by [GameSetup]; here the page
 * is put on the screen and the game is started.
 */
class MainActivity : Activity(), TurnedScreen {
    companion object {
        private const val REQ_MANAGE_STORAGE = 1001
        private const val REQ_EXPORT_LAYOUT = 1004
        private const val REQ_IMPORT_LAYOUT = 1005
        private const val REQ_PICK_DRIVER = 1006
        private const val REQ_PICK_JRE = 1007
        /** How long a start waits for Steam to say whether the game has a newer version. */
        private const val STEAM_WAIT_MS = 4000L
        private const val KEY_SECTION = "game_section"
        private const val KEY_SCROLL = "game_scroll"

        /** GameLibrary id of the game this screen is for; without it the game opened last. */
        const val EXTRA_GAME_ID = "game_id"
        /** Set by the library's Play button after its confirmation: the page starts the game once it is built. */
        const val EXTRA_AUTOSTART = "autostart"

        /** The section to open at ([SEC_SAVES]); without it the first page. */
        const val EXTRA_SECTION = "section"
        const val SEC_SAVES = GameSettingsList.SAVES

        /** The page made last: turning the screen makes another one while a driver is still being unpacked. */
        private var latest = java.lang.ref.WeakReference<MainActivity>(null)

        private fun chooseDriver(ctx: Context, gameId: String, driverId: String) {
            val here = latest.get()?.takeIf { !it.isFinishing && !it.isDestroyed && it::page.isInitialized && it.game.id == gameId }
            if (here == null) ctx.getSharedPreferences(GameLibrary.prefsName(gameId), Context.MODE_PRIVATE).edit().putString(LogStorage.KEY_VK_DRIVER, driverId).apply()
            else {
                here.setup.lookAgain()
                here.setup.driverId = driverId
                here.setup.save()
                here.page.refresh()
            }
        }
    }

    private lateinit var ui: UiKit
    /** The game this screen is for (set first thing in onCreate; the activity finishes when there is none). */
    private lateinit var game: GameEntry
    private lateinit var setup: GameSetup
    private lateinit var list: GameSettingsList
    private lateinit var page: GameHome
    private lateinit var saves: SavesUi
    private lateinit var logs: GameLogs
    private lateinit var pad: PadNav
    private val live get() = setup.live

    override fun onCreate(savedInstanceState: Bundle?) {
        LauncherTheme.apply(this)
        super.onCreate(savedInstanceState)
        latest = java.lang.ref.WeakReference(this)
        L10n.load(this)
        // Opened by a game that quit and asked for another app of its own ([Relaunch]): that app's page, started at once.
        val relaunchExe = intent.getStringExtra(Relaunch.EXTRA_EXE)
        if (relaunchExe != null) {
            intent.removeExtra(Relaunch.EXTRA_EXE)
            val target = if (savedInstanceState == null) GameLibrary.forProgram(this, relaunchExe, intent.getStringExtra(Relaunch.EXTRA_FROM)) else null
            if (target != null) {
                intent.putExtra(EXTRA_GAME_ID, target.id)
                intent.putExtra(EXTRA_AUTOSTART, true)
                relaunchArgs = intent.getStringArrayExtra(Relaunch.EXTRA_ARGS) ?: emptyArray()
                relaunchDataDir = intent.getStringExtra(Relaunch.EXTRA_DATA_DIR)?.takeIf { it.isNotEmpty() }
                relaunchLogDir = intent.getStringExtra(Relaunch.EXTRA_LOG_DIR)?.takeIf { it.isNotEmpty() && File(it).isDirectory }
                StoreLog.i("MLR_STORE", "relaunch: ${target.name} (${target.appDir}) with ${relaunchArgs?.size} arguments, data ${relaunchDataDir ?: "its own"}")
            } else if (savedInstanceState == null) {
                Toast.makeText(this, str(R.string.the_game_asked_to_start_which, relaunchExe), Toast.LENGTH_LONG).show()
            }
        }
        val entry = GameLibrary.select(this, intent.getStringExtra(EXTRA_GAME_ID) ?: GameLibrary.lastGameId(this))
        if (entry == null) {
            // No such game (removed meanwhile, or the screen was opened without one): back to the library.
            startActivity(Intent(this, LibraryActivity::class.java))
            finish()
            return
        }
        game = entry
        LauncherTheme.load(this, entry.id)
        GameLibrary.clearUpdated(this, entry.id)
        ui = UiKit(this, oncePerPress = true)
        ui.fullScreen(window)
        ui.fadeBetweenScreens(this)
        setup = GameSetup(this, entry)
        setup.load()

        saves = SavesUi(this, ui, entry)
        logs = GameLogs(this, ui, entry)
        list = GameSettingsList(this, ui, setup, listHost)
        page = GameHome(this, ui, entry, list.options(), list.sections(), pageHost)
        // What the game's files say about MetalFX, and what the bundle has to start: found off the UI thread, the settings
        // that depend on it follow.
        setup.startMfxProbe { s -> runOnUiThread { if (!isFinishing && !isDestroyed) { setup.mfx = s; page.update() } } }
        findLaunchTargets()
        // The branches a game from Steam has are in the store's list, which may not have been read yet.
        if (setup.isSteamInstall()) Thread({
            SteamStore.load(applicationContext)
            runOnUiThread { if (!isFinishing && !isDestroyed) page.update() }
        }, "mlr-steam-list").start()
        shape = WindowShape.of(resources.configuration)
        val root = FrameLayout(this).apply { setBackgroundColor(Ui.BG) }
        pageRoot = root
        root.addView(page.view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // Temporary stage-1 probe buttons (Import JRE + java -version in its own process).
        val probeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(ui.ghost(str(R.string.jre_btn_manage)) { showImportJreDialog() },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(8)
                })
            addView(ui.primary("PROBE java -version") { startJavaProbe() })
        }
        root.addView(probeBar,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL).apply {
                rightMargin = dp(8)
            })
        // targetSdk 35 draws edge-to-edge. The status bar is hidden and the screen runs under the camera cut-out (the
        // player's wish): the navigation bar is kept clear, and the page makes room for the keyboard.
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.navigationBars())
            pad.fit(bars.left, bars.right, bars.bottom)
            // The gamepad's hints, when they are there, stand between the page and the system's bar.
            val strip = pad.stripHeight
            v.setPadding(bars.left, 0, bars.right, strip)
            page.insets(if (strip > 0) 0 else bars.bottom, (insets.getInsets(WindowInsets.Type.ime()).bottom - strip).coerceAtLeast(0))
            insets
        }
        // Over the page: the picture of a start (LoadingView, the one the game screen opens with). It is shown the
        // moment a start goes to the game screen and stays until that screen has drawn, so the way into the game is
        // one still picture instead of this page, then an empty screen, then the loading screen.
        launchSplash = LoadingView(this, game).apply {
            starting()
            visibility = View.GONE
        }
        setContentView(FrameLayout(this).apply {
            addView(root)
            addView(launchSplash, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        })
        pad = PadNav.screen(this, object : PadHost() {
            override fun scope(): View? = root.takeIf { launchSplash.visibility != View.VISIBLE }
            override fun screen(): String = "game" + if (page.sideList == null) page.open ?: "" else ""
            override fun canBack(): Boolean = true
            @Suppress("DEPRECATION")
            override fun back() = onBackPressed()
            override fun first(): View? = if (page.open == null || page.sideList != null) page.playButton else null
            override fun side(): View? = page.sideList
            override fun canSearch(): Boolean = true
            override fun search() = page.openSearch()
            override fun shoulder(dir: Int) = page.step(dir)
            override fun action(): PadAction = PadAction(str(R.string.play)) { page.playButton.performClick() }
            override fun hasMenu(): Boolean = true
            override fun menu() = gameMenu()
            override fun stripChanged() = root.requestApplyInsets()
        })
        (root.parent as FrameLayout).addView(pad.strip, 1,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(PadStrip.HIGH), android.view.Gravity.BOTTOM))
        // A game opened from the library always starts on its main page (the player's wish, 0.1.58) unless a part of it was
        // asked for; only a screen the system rebuilt (rotation, the process brought back) returns to what it showed.
        page.show(if (savedInstanceState != null) savedInstanceState.getString(KEY_SECTION) else intent.getStringExtra(EXTRA_SECTION), animate = false)
        savedInstanceState?.let { page.scroll = it.getInt(KEY_SCROLL) }
        // Only on the first creation: a rebuilt screen (rotation) must not start the game a second time.
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_AUTOSTART, false)) {
            intent.removeExtra(EXTRA_AUTOSTART)
            // "Play" in the library (user, 2026-12-10): the game starts without this page showing first; the page
            // goes away once the game screen is up, so the way back leads to the library. It shows only when the start
            // stops here (missing files, a choice to make): the player then needs it.
            autostart = true
            // The start's picture from the first frame (the library showed the same one when "Play" was pressed; up to
            // 0.2.92 this was an empty screen until the game's own appeared). It goes away, and the page shows, only when
            // the start stops here.
            launchSplash.visibility = View.VISIBLE
            root.post { startWhenNoGameRuns(0) }
            root.postDelayed({ if (!isFinishing && !isDestroyed && !startingGame && steamWait == null && relaunchArgs == null) launchSplash.visibility = View.GONE }, 1500L)
        }
    }

    private lateinit var launchSplash: LoadingView
    /** Holds the page, [GameHome.view]. */
    private lateinit var pageRoot: FrameLayout
    private lateinit var shape: WindowShape

    /** The phone was turned: the page is laid out anew under whatever is open over it ([WindowShape]). */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::pad.isInitialized || WindowShape.of(newConfig) == shape) return
        shape = WindowShape.of(newConfig)
        ui.fullScreen(window)
        WindowWidths.turned(this)
        val was = page
        val now = GameHome(this, ui, game, list.options(), list.sections(), pageHost)
        now.takeOver(was)
        page = now
        pageRoot.removeView(was.view)
        pageRoot.addView(now.view, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        pageRoot.requestApplyInsets()
        staleWindow = !hasWindowFocus()
    }

    /** A window opened from a page that is gone is still there: what it changes shows once it is closed. */
    private var staleWindow = false

    override fun chosenAfterTurn() = page.refresh()

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !staleWindow) return
        staleWindow = false
        page.refresh()
    }

    /** Set when another app of the game asked for this one ([Relaunch]): its arguments, for the next start only. */
    private var relaunchArgs: Array<String>? = null
    /** With [relaunchArgs]: the data folder of the app that asked (one HOME, as on a Mac); null = this game's own. */
    private var relaunchDataDir: String? = null
    /**
     * With [relaunchArgs]: the logs folder of the app that asked, where this start's log goes too. A program a game
     * unpacks into its own data and starts (Path of Exile's updater: a copy in tmp, then the client it installs into
     * Application Support) has its .app in the app's private storage, so its logs folder was out of the player's reach
     * (0.4.6: no log of those starts could be sent).
     */
    private var relaunchLogDir: String? = null

    /**
     * The autostart. After a [Relaunch] the process of the game that asked is still ending: the start waits for it
     * (up to 30 s; a game saving as it quits takes a few), else "a game is already running" would stop it.
     */
    private fun startWhenNoGameRuns(tries: Int) {
        if (isFinishing || isDestroyed) return
        if (relaunchArgs != null && tries < 100 && GameRemoval.gameRunning(this)) {
            launchSplash.postDelayed({ startWhenNoGameRuns(tries + 1) }, 300L)
            return
        }
        launchGame()
        if (!startingGame && steamWait == null) {
            launchSplash.visibility = View.GONE
            relaunchArgs = null
            relaunchDataDir = null
            relaunchLogDir = null
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!::page.isInitialized) return
        outState.putString(KEY_SECTION, page.picked)
        if (page.picked == page.open) outState.putInt(KEY_SCROLL, page.scroll)
    }

    override fun onResume() {
        super.onResume()
        if (!::game.isInitialized) return
        LauncherTheme.load(this, game.id)
        rereadLayouts?.invoke()
        // Back on this screen: "Start" works again, and the picture of the start that led away goes.
        val returnedFromGame = startingGame
        if (startingGame) {
            startingGame = false
            finishWhenCovered = false  // the game screen never covered this page: it stays
            if (::launchSplash.isInitialized) launchSplash.visibility = View.GONE
        }
        // Another screen of this process may have selected another game meanwhile.
        GameLibrary.select(this, game.id)
        // The in-game panel may have changed these while the launcher was in the background; the game may have run its
        // MetalFX upscaler for the first time, a component may have been installed.
        setup.lookAgain()
        setup.reloadLive()
        setup.dropMissingDriver()
        setup.mfxRan = MetalFxProbe.hasRun(setup.dataDir())
        // A game that starts with Steam: the host signs in while the player looks at this screen, so "Start" does not
        // wait for the whole sign-in (user, 2026-12-08: the wait was too long). Nothing when it already runs.
        if (setup.steamMode && setup.canUseSteamMode() && SteamRuntime.installedVersion(this) != null && SteamHost.signedIn(this) &&
            !SteamHost.alive(this)) {
            runCatching { SteamHost.start(this, setup.steamAppId(), null) }
        }
        page.refresh()
        logs.load(latest = true)
        updateSettled = false
        SteamUpdates.onChange = { runOnUiThread { if (!isFinishing && !isDestroyed) page.update() } }
        SteamUpdates.lookAt(this, game)
    }

    override fun onPause() {
        super.onPause()
        if (!::game.isInitialized) return
        SteamUpdates.onChange = null
        // The player left while Steam was asked: the game does not start behind their back.
        steamWait?.let { launchSplash.removeCallbacks(it); launchSplash.visibility = View.GONE }
        steamWait = null
        setup.save()
    }

    // ---------------------------------------------------------------- the page

    private val listHost = object : GameSettingsList.Host {
        override fun changed() {
            setup.save()
            page.update()
        }
        override fun rebuild() = page.refresh()
        override fun compileNow() = launchGame(psoWarmupOnly = true)
        override fun clearCache() = clearCacheDialog()
        override fun installDriver() = Components.pickDriver(this@MainActivity, REQ_PICK_DRIVER)
        override fun deleteDriver(d: DriverStore.Driver) = Components.confirmDeleteDriver(this@MainActivity, d) {
            chooseDriver(applicationContext, game.id, if (DriverStore.find(applicationContext, d.id) == null) DriverStore.SYSTEM_ID else d.id)
        }
        override fun openLibrary(tab: Int) = backToLibrary(tab)
        override fun openSteamParts() {
            startActivity(Intent(this@MainActivity, LibraryActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(LibraryActivity.EXTRA_TAB, LibraryActivity.TAB_STORE)
                .putExtra(LibraryActivity.EXTRA_STEAM_PARTS, setup.steamAppId()))
            finish()
        }
        override fun chooseBranch(b: SteamSession.Branch) = switchBranch(b)
        override fun saves(): View = saves.build()
        override fun layouts(): View = layoutsBlock()
        override fun log(): View = logs.view()
    }

    private val pageHost = object : GameHome.Host {
        override fun save() = setup.save()
        override fun play() = launchGame()
        override fun back() = backToLibrary()
        override fun menu() = gameMenu()
        override fun notice() = startBlocker(gameRootPath())?.let { GameHome.Notice(it.title, it.detail, it.hint) { it.action() } } ?: update()
        override fun quick() = list.quick()
    }

    /** Another branch of a game installed from Steam: what differs is downloaded into its folder, like an update. */
    private fun switchBranch(b: SteamSession.Branch) {
        val steam = SteamStore.games.firstOrNull { it.appId == setup.steamAppId() } ?: return
        if (b.name == SteamStore.branchOf(this, steam.appId)) return
        val u = SteamUpdates.switched(this, game, steam, b.name)
        if (u == null) {
            SteamStore.setBranch(this, steam.appId, b.name)
            Toast.makeText(this, str(R.string.branch_has_the_same_files), Toast.LENGTH_LONG).show()
            page.update()
            return
        }
        // Back to the usual version there is nothing to look at; any other may be for Intel only, or for no Mac at all.
        val usual = b.name == SteamSession.PUBLIC
        val note = str(R.string.switch_to_branch_note)
        val dialog = AlertDialog.Builder(this)
            .setTitle(str(R.string.switch_to_branch, if (usual) SteamStore.label(b) else b.name))
            .setMessage(if (usual) note else note + "\n\n" + str(R.string.checking))
            .setNegativeButton(str(R.string.cancel), null)
            .setPositiveButton(str(R.string.switch_over)) { _, _ ->
                // The choice is kept with the download: refused on a mobile network, the game stays what it is.
                SteamUpdates.begin(this, listOf(u), before = { SteamStore.setBranch(this, steam.appId, b.name) }) {
                    Toast.makeText(this, str(R.string.the_update_is_in_downloads), Toast.LENGTH_SHORT).show()
                    page.update()
                }
            }
            .setOnDismissListener { if (!isFinishing && !isDestroyed) page.update() }
            .show()
        if (usual) return
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
        Thread({
            SteamUpdates.noteFiles(applicationContext, game, steam)
            val found = runCatching { SteamStore.lookAt(applicationContext, steam, SteamStore.choiceFor(applicationContext, steam).copy(branch = b.name)) }
                .onFailure { StoreLog.i("MLR_STEAM", "branch ${b.name} of ${steam.name}: $it") }.getOrNull()
            if (found != null) StoreLog.i("MLR_STEAM", "branch ${b.name} of ${steam.name}: ${found.describe()}")
            runOnUiThread {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                dialog.setMessage(note + "\n\n" + str(when (found?.result) {
                    null -> R.string.no_answer_from_steam
                    StoreListing.ARM64 -> R.string.branch_will_run
                    StoreListing.INTEL_ONLY -> R.string.branch_is_for_intel
                    else -> R.string.branch_has_no_mac_program
                }))
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = found?.result == StoreListing.ARM64
            }
        }, "mlr-steam-branch").start()
    }

    /** Steam has a newer version of the game ([SteamUpdates.lookAt], when this page was opened). */
    private fun update(): GameHome.Notice? = SteamUpdates.of(game)?.let { u ->
        GameHome.Notice(str(R.string.update_available), SteamUpdateSheet.version(u), str(R.string.tap_to_update), blocks = false) {
            SteamUpdates.begin(this, listOf(u)) {
                Toast.makeText(this, str(R.string.the_update_is_in_downloads), Toast.LENGTH_SHORT).show()
                page.update()
            }
        }
    }

    private fun gameMenu() = Sheet.show(this, game.name, listOf(
        Sheet.Item(Icon.INFO, str(R.string.details), GameLibrary.about(game)) { GameDetails(this).show(game, GameLibrary.load(this)) {} },
        Sheet.Item(Icon.LOG, str(R.string.logs), str(R.string.run_log)) { page.show(GameSettingsList.LOGS, animate = true) },
        // From here the game may be gone afterwards: back to the library then.
        Sheet.Item(Icon.TRASH, str(R.string.delete), str(R.string.delete_game_note), danger = true) { RemoveDialog(this, ui) { backToLibrary() }.show(game) },
    ))

    /** The on-screen layouts. The list is read from disk each time: the game process (editor, in-game panel) changes it too. */
    private fun layoutsBlock(): View {
        var profiles = ControlStore.load(this)
        lateinit var block: LayoutGallery
        block = LayoutGallery(this, ui, { profiles }, onChanged = { page.update() },
            onEdit = { startActivity(Intent(this, LayoutEditActivity::class.java).putExtra(LayoutEditActivity.EXTRA_GAME_ID, game.id)) },
            // A layout as a JSON file, through the system's file picker (the clipboard works in the game as well).
            onExportFile = { name, text ->
                layoutExportText = text
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(Intent.EXTRA_TITLE, name)
                }, REQ_EXPORT_LAYOUT)
            },
            onImportFile = {
                onLayoutFile = { text ->
                    // The list as it is on disk now: the game may have changed it since this screen was built.
                    profiles = ControlStore.load(this)
                    block.importText(text)
                }
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }, REQ_IMPORT_LAYOUT)
            }, wide = ui.landscape)
        rereadLayouts = {
            if (block.root.isAttachedToWindow) {
                profiles = ControlStore.load(this)
                block.refresh()
            }
        }
        block.root.setPadding(0, dp(8), 0, dp(12))
        return block.root
    }

    /** Back from the editor or from the game: the layouts on the page as they are now. */
    private var rereadLayouts: (() -> Unit)? = null

    /**
     * A bundle with more than one thing to start (the game and its own launcher, say). It is looked through off the UI
     * thread (folders listed, a header read per file; slower still for a game on a USB drive).
     */
    private fun findLaunchTargets() {
        val app = File(game.appDir)
        val mainExe = setup.exe()
        Thread({
            val targets = runCatching { MacBundles.launchTargets(app, mainExe) }.getOrDefault(emptyList())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setup.launchTargets = targets
                if (targets.size > 1) page.update()
            }
        }, "mlr-launch-targets").start()
    }

    /** The game's folder: the library entry's (another folder = add the game again in the library). */
    private fun gameRootPath(): String = game.dataRoot.trim()

    /**
     * Stage-1 probe: starts `java -version` in the ":probe" service (its own process) through the same loader as a
     * game. Prefers the saved imported macOS ARM64 JRE (validated before launch); falls back to the bundled Cristalix
     * runtime only when no imported JRE is configured.
     */
    private fun startJavaProbe() {
        val data = setup.dataDir()
        val cristalix = File(data, "home/Library/Application Support/cristalix")
        val runtimeBin = File(cristalix, "runtime/bin")
        val savedJre = ImportJre.getSavedJreFolder(this)

        val probeExe: File
        val probeCwd: File
        val jreFolderArg: String?
        val sourceLabel: String

        if (savedJre != null) {
            val validation = ImportJre.validateJreFolder(savedJre)
            if (!validation.valid) {
                showJreErrorDialog(str(R.string.jre_probe_error_invalid_imported, validation.reason))
                return
            }
            probeExe = File(savedJre, "bin/java")
            probeCwd = File(savedJre, "bin")
            jreFolderArg = savedJre.absolutePath
            sourceLabel = "imported ARM64 JRE" + (validation.javaVersion?.let { " ($it)" } ?: "")
        } else {
            val bundledJava = File(runtimeBin, "java")
            if (!bundledJava.isFile) {
                showJreErrorDialog("No imported JRE configured and bundled runtime was not found: ${bundledJava.absolutePath}")
                return
            }
            probeExe = bundledJava
            probeCwd = runtimeBin
            jreFolderArg = null
            sourceLabel = "bundled runtime"
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val logFile = File(LogStorage.getLogsDir(this), "java_probe_${stamp}.log")
        val env = arrayOf("C7X_BOOTSTRAPPER=" + File(cristalix, "bin/CristalixLauncher").absolutePath)
        val driver = DriverStore.find(this, setup.driverId)
        runCatching {
            JavaProbeService.start(
                this,
                gameRootPath(),
                data.absolutePath,
                logFile.absolutePath,
                probeExe.absolutePath,
                arrayOf("-version"),
                env,
                probeCwd.absolutePath,
                driver?.dir?.absolutePath ?: "",
                driver?.libraryName ?: "",
                jreFolder = jreFolderArg,
            )
        }.onFailure {
            Toast.makeText(this, "Java probe failed to start: $it", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "Java probe started ($sourceLabel): ${logFile.absolutePath}", Toast.LENGTH_LONG).show()
    }

    // ---------------------------------------------------------------- macOS ARM64 JRE import dialog

    private class JreDialogViews(
        val dialog: AlertDialog,
        val statusText: TextView,
        val selectedFileText: TextView,
        val progress: ProgressBar,
        val selectBtn: Button,
        val importBtn: Button,
        val deleteBtn: Button,
        val cancelBtn: Button,
    )

    private var jreDialogViews: JreDialogViews? = null
    private var jreSelectedUri: Uri? = null
    private var jreSelectedName: String? = null
    private var jreImportBusy = false

    private fun showImportJreDialog() {
        jreDialogViews?.dialog?.takeIf { it.isShowing }?.let { return }
        val view = layoutInflater.inflate(R.layout.import_jre_dialog, null)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.import_jre_title)
            .setView(view)
            .create()
        val views = JreDialogViews(
            dialog = dialog,
            statusText = view.findViewById(R.id.txt_jre_status),
            selectedFileText = view.findViewById(R.id.txt_selected_file),
            progress = view.findViewById(R.id.progress_import),
            selectBtn = view.findViewById(R.id.btn_select_file),
            importBtn = view.findViewById(R.id.btn_import),
            deleteBtn = view.findViewById(R.id.btn_delete_jre),
            cancelBtn = view.findViewById(R.id.btn_cancel),
        )
        jreDialogViews = views
        dialog.setOnDismissListener {
            if (jreDialogViews === views) jreDialogViews = null
        }

        views.selectBtn.setOnClickListener {
            if (jreImportBusy) return@setOnClickListener
            val pickIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("application/gzip", "application/x-gzip", "application/x-compressed-tar", "application/octet-stream"),
                )
            }
            startActivityForResult(pickIntent, REQ_PICK_JRE)
        }

        views.importBtn.setOnClickListener {
            if (jreImportBusy) return@setOnClickListener
            val uri = jreSelectedUri
            val name = jreSelectedName ?: "jre.tar.gz"
            if (uri == null) {
                Toast.makeText(this, str(R.string.jre_no_file_selected), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            runJreImport(uri, name)
        }

        views.deleteBtn.setOnClickListener {
            if (jreImportBusy) return@setOnClickListener
            confirmDeleteJre()
        }

        views.cancelBtn.setOnClickListener {
            if (!jreImportBusy) dialog.dismiss()
        }

        refreshImportJreDialog()
        dialog.show()
    }

    private fun refreshImportJreDialog() {
        val views = jreDialogViews ?: return
        val saved = ImportJre.getSavedJreFolder(this)
        val source = ImportJre.getSavedJreSource(this)
        val hasSaved = saved != null

        if (saved == null) {
            views.statusText.text = str(R.string.jre_status_none)
            views.importBtn.text = str(R.string.btn_import)
            views.deleteBtn.visibility = View.GONE
        } else {
            val validation = ImportJre.validateJreFolder(saved)
            if (validation.valid) {
                val label = listOfNotNull(validation.javaVersion, source).joinToString(" · ").ifEmpty { saved.name }
                views.statusText.text = str(R.string.jre_status_imported, label)
            } else {
                views.statusText.text = str(R.string.jre_status_invalid, validation.reason)
            }
            views.importBtn.text = str(R.string.btn_reimport)
            views.deleteBtn.visibility = View.VISIBLE
        }

        val selName = jreSelectedName
        if (selName != null && jreSelectedUri != null) {
            views.selectedFileText.text = str(R.string.jre_selected_file, selName)
            views.selectedFileText.visibility = View.VISIBLE
        } else {
            views.selectedFileText.visibility = View.GONE
        }

        views.progress.visibility = if (jreImportBusy) View.VISIBLE else View.GONE
        views.dialog.setCancelable(!jreImportBusy)
        views.selectBtn.isEnabled = !jreImportBusy
        views.importBtn.isEnabled = !jreImportBusy && jreSelectedUri != null
        views.deleteBtn.isEnabled = !jreImportBusy && hasSaved
        views.cancelBtn.isEnabled = !jreImportBusy
    }

    private fun runJreImport(uri: Uri, name: String) {
        jreImportBusy = true
        jreDialogViews?.statusText?.text = str(R.string.jre_importing)
        refreshImportJreDialog()
        val app = applicationContext
        Thread({
            val result = ImportJre.importFromUri(app, uri, name) { status ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        jreDialogViews?.statusText?.text = status
                    }
                }
            }
            runOnUiThread {
                jreImportBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result.ok) {
                    val label = result.javaVersion ?: "ARM64"
                    val baseMsg = str(R.string.jre_import_success, label)
                    val fullMsg = if (result.skippedLinks > 0) {
                        baseMsg + "\n" + str(R.string.jre_skipped_links_note, result.skippedLinks)
                    } else baseMsg
                    Toast.makeText(this, fullMsg, Toast.LENGTH_LONG).show()
                } else {
                    val detail = if (result.detail.isNotEmpty()) "${result.message}: ${result.detail}" else result.message
                    showJreErrorDialog(str(R.string.jre_import_failed, detail))
                }
                refreshImportJreDialog()
            }
        }, "mlr-import-jre").start()
    }

    private fun confirmDeleteJre() {
        AlertDialog.Builder(this)
            .setTitle(R.string.jre_delete_confirm_title)
            .setMessage(R.string.jre_delete_confirm_message)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_delete_jre) { _, _ ->
                val ok = ImportJre.deleteImportedJre(applicationContext)
                jreSelectedUri = null
                jreSelectedName = null
                Toast.makeText(
                    this,
                    str(if (ok) R.string.jre_deleted else R.string.jre_delete_failed),
                    Toast.LENGTH_SHORT,
                ).show()
                refreshImportJreDialog()
            }
            .show()
    }

    private fun showJreErrorDialog(message: String) {
        val view = layoutInflater.inflate(R.layout.error_dialog, null)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.error_title)
            .setView(view)
            .create()
        view.findViewById<TextView>(R.id.txt_message).text = message
        view.findViewById<Button>(R.id.btn_ok).setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun queryDisplayName(uri: Uri): String {
        val fromResolver = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull()
        return fromResolver?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "jre.tar.gz"
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun backToLibrary(tab: Int = LibraryActivity.TAB_GAMES) {
        startActivity(Intent(this, LibraryActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(LibraryActivity.EXTRA_TAB, tab))
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (DropDown.close() || Sheet.close() || (::page.isInitialized && page.back())) return
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    // ---------------------------------------------------------------- game file check

    /**
     * Why a start is impossible: [title] after "Cannot start:", [detail], [hint] = what a tap on the notice does
     * ("" when a tap can do nothing about it). [onStart]: the Start button does the same (it opens what fixes the
     * problem); otherwise Start only says why.
     */
    private class Blocker(val title: String, val detail: String, val hint: String, val onStart: Boolean = true,
                          val action: () -> Unit)

    private fun requestAllFilesAccess() {
        startActivityForResult(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")),
            REQ_MANAGE_STORAGE,
        )
    }

    /** The first reason a normal start cannot work, or null. */
    private fun startBlocker(rootPath: String): Blocker? {
        val root = File(rootPath)
        val exe = setup.exe()
        val appName = File(game.appDir).name
        // Up to 0.2.90 every notice sent the player to the System tab, which shows nothing about a missing game.
        val toLibrary = str(R.string.tap_back_to_the_library)
        return when {
            game.problem.isNotEmpty() -> Blocker(str(R.string.this_game_cannot_run),
                game.shownProblem(), "", onStart = false) {}
            !Environment.isExternalStorageManager() -> Blocker(str(R.string.no_file_access),
                str(R.string.all_files_access_is_needed_to),
                str(R.string.tap_grant_access)) { requestAllFilesAccess() }
            // A game on a USB drive or a memory card that is not plugged in: nothing to add again, the drive is to be
            // connected (up to 0.3.49 the notice said the folder did not exist and sent the player to the library).
            !root.isDirectory && !game.isNet && StoragePaths.missingVolume(rootPath) != null ->
                Blocker(str(R.string.the_drive_is_not_connected),
                    str(R.string.the_game_is_on_a_usb, rootPath),
                    str(R.string.tap_check_again), onStart = true) { setup.lookAgain(); page.refresh() }
            !root.isDirectory -> Blocker(str(R.string.game_folder_not_found),
                str(R.string.does_not_exist_if_the_game, rootPath),
                toLibrary, onStart = false) { backToLibrary() }
            // Its files are part old, part new: such a game crashes at its start or damages its saves.
            StoreJob.changing(this, game.appDir) != null -> Blocker(str(R.string.the_game_is_being_updated),
                str(R.string.it_can_start_when_the_update),
                str(R.string.tap_to_downloads), onStart = true) { backToLibrary(LibraryActivity.TAB_DOWNLOADS) }
            !exe.isFile -> Blocker(str(R.string.no_game_in_this_folder),
                str(R.string.is_missing_if_was_moved_add, exe.absolutePath, appName),
                toLibrary, onStart = false) { backToLibrary() }
            !exe.canRead() -> Blocker(str(R.string.the_game_cannot_be_read),
                str(R.string.no_read_permission, exe.absolutePath),
                "", onStart = false) {}
            else -> null
        }
    }

    // ---------------------------------------------------------------- launch

    /** What this start opens when the bundle has more than one thing to start; null = the bundle's main executable. */
    private var launchOverride: String? = null

    /**
     * True when the start may go on. False when the player is being asked what to open: the bundle has several
     * things to start and no choice is kept for it; the start is made again from the answer.
     */
    private fun launchTargetChosen(again: () -> Unit): Boolean {
        if (launchOverride != null) return true
        // What the page found when it opened; a start that comes before that answer (the library's "Play") looks
        // itself, with the executable the library already knows (no second read of the whole bundle).
        val targets = setup.launchTargets ?: runCatching { MacBundles.launchTargets(File(game.appDir), setup.exe()) }.getOrDefault(emptyList())
        if (targets.size < 2) return true
        val saved = setup.launchTarget
        if (saved != null && targets.any { it.file.absolutePath == saved }) { launchOverride = saved; return true }
        var picked = 0
        val remember = android.widget.CheckBox(this).apply {
            text = str(R.string.remember_the_choice_it_can_be)
            setTextColor(Ui.MUTED)
        }
        AlertDialog.Builder(this)
            .setTitle(str(R.string.what_to_open))
            .setSingleChoiceItems(targets.map { list.targetLabel(it) }.toTypedArray(), 0) { _, which -> picked = which }
            .setView(LinearLayout(this).apply { setPadding(dp(20), 0, dp(20), 0); addView(remember) })
            .setNegativeButton(str(R.string.cancel), null)
            .setPositiveButton(str(R.string.start_2)) { _, _ ->
                val path = targets[picked].file.absolutePath
                if (remember.isChecked) setup.launchTarget = path
                launchOverride = path
                again()
            }
            .show()
        return false
    }

    /**
     * A start is on its way to the game screen. Until the player is back on this screen further presses of "Start"
     * do nothing: up to 0.2.92 each press opened a game screen of its own (the page stays under the finger for a
     * moment while the game's process comes up), and the game then started once per press, one after another.
     */
    private var startingGame = false

    /** The start waits for Steam's answer ([steamAnswered]); null = it does not. */
    private var steamWait: Runnable? = null
    /** The question about a newer version is behind this start. */
    private var updateSettled = false

    /**
     * True when the start may go on. A game installed from Steam is looked at for a newer version before it starts: the answer
     * is waited for a moment under the start's picture, and a newer version is the player's choice - update now, or play what is
     * there. [again] makes the start.
     */
    private fun steamAnswered(again: () -> Unit): Boolean {
        if (updateSettled || game.installedBy != "steam" || relaunchArgs != null || !SteamUpdates.asksBeforeStart(this)) return true
        SteamUpdates.lookAt(this, game)
        if (!SteamUpdates.looking(game)) return !askAboutUpdate(again)
        val until = android.os.SystemClock.elapsedRealtime() + STEAM_WAIT_MS
        launchSplash.visibility = View.VISIBLE
        val wait = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                if (SteamUpdates.looking(game) && android.os.SystemClock.elapsedRealtime() < until) { launchSplash.postDelayed(this, 80L); return }
                steamWait = null
                if (!askAboutUpdate(again)) again()
                if (!startingGame) launchSplash.visibility = View.GONE
            }
        }
        steamWait = wait
        launchSplash.postDelayed(wait, 80L)
        return false
    }

    /** Asks when there is something to ask about. */
    private fun askAboutUpdate(again: () -> Unit): Boolean {
        updateSettled = true
        val u = SteamUpdates.toOffer(this, game) ?: return false
        SteamUpdateSheet(this, ui).ask(u, play = again, update = { SteamUpdates.begin(this, listOf(u)) { backToLibrary(LibraryActivity.TAB_DOWNLOADS) } })
        return true
    }

    private fun launchGame(psoWarmupOnly: Boolean = false) {
        if (startingGame || steamWait != null) return
        // One game at a time. A game that is still closing (the player has just quit it) is waited for under a window
        // of its own, and the start then goes on by itself (GameClosing); one that runs gets a word to the player.
        if (GameClosing.holdsUp(this, ui) { if (!isFinishing && !isDestroyed) launchGame(psoWarmupOnly) }) return
        setup.save()
        // A game from a PC: Wi-Fi and the PC answering first (NetHosts); the game process connects again by itself.
        if (game.isNet && !NetHosts.recentlyReady(game.id)) {
            NetHosts.prepareStart(this, game) {
                NetHosts.markReady(game.id)
                launchGame(psoWarmupOnly)
            }
            return
        }
        if (!psoWarmupOnly && !steamAnswered { launchGame() }) return
        if (!launchTargetChosen { launchGame(psoWarmupOnly) }) return
        val gameRoot = gameRootPath()
        val exe = launchOverride?.let { File(it) } ?: setup.exe()
        if (!psoWarmupOnly) {
            // What the library found out about the bundle and its folder (no list of game files: every version a store
            // gives is started; user, 2026-12-11).
            val blocker = startBlocker(gameRoot)
            if (blocker != null) {
                Toast.makeText(this, str(R.string.cannot_start) + blocker.title, Toast.LENGTH_LONG).show()
                if (blocker.onStart) blocker.action()
                return
            }
        }
        if (!Environment.isExternalStorageManager()) {
            Toast.makeText(this, str(R.string.grant_all_files_access_first), Toast.LENGTH_LONG).show()
            requestAllFilesAccess()
            return
        }
        if (!exe.exists() || !exe.canRead()) {
            Toast.makeText(this, str(R.string.game_file_unavailable, exe.absolutePath), Toast.LENGTH_LONG).show()
            return
        }
        val driver = DriverStore.find(this, setup.driverId)
        val mesa = driver != null && driver.isMesa
        // The debug section's switch: off = none of its values reach the game.
        val dbg = setup.debugMode

        val dir = (relaunchLogDir?.let { File(it) } ?: logs.dir()).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val logFile = File(dir, "machlator_${stamp}.log")
        val dataDir = (relaunchDataDir?.let { File(it) } ?: setup.dataDir()).apply { mkdirs() }

        setup.prefs().edit().putString(LogStorage.KEY_LAST_LOG, logFile.absolutePath).apply()
        logs.selected = logFile

        // "Steam" mode: the game's own start screen signs the Steam host in first (user, 2026-12-10: there, before the
        // pipelines are compiled, not on this page), then the game starts with Valve's client or, if the player chooses,
        // offline. Only a Steam install shows the switch, so only one starts with Steam (a stored "on" of another game is kept).
        val steamApp = if (setup.steamMode && !psoWarmupOnly && setup.canUseSteamMode()) setup.steamAppId() else 0
        // Steam Cloud saves, both ways, with every start with Steam (owner, 2026-12-18 and 22: on by default on Android; the
        // debug switch MACHLATOR_CLOUD_SAVES=off turns it off): the runtime needs the game's save rules, which the
        // launcher's own Steam session reads meanwhile.
        val cloudSaves = steamApp > 0 && !(dbg && "MACHLATOR_CLOUD_SAVES=off" in LogStorage.parseEnvVars(setup.envVars))
        if (cloudSaves) SteamStore.writeCloudRules(this, steamApp, dataDir)
        startGameNow(psoWarmupOnly, gameRoot, exe, driver, mesa, dbg, logFile, dataDir, steamApp, cloudSaves)
    }

    private fun startGameNow(psoWarmupOnly: Boolean, gameRoot: String, exe: File, driver: DriverStore.Driver?, mesa: Boolean,
                             dbg: Boolean, logFile: File, dataDir: File, steamApp: Int, cloudSaves: Boolean = false) {
        // EXPERIMENTAL (branch experimental/steam): downloads from the stores make way for the game.
        StoreJob.pauseForGame(this)
        if (!psoWarmupOnly) GameLibrary.notePlayed(this, game.id)
        val intent = Intent(this, GameActivity::class.java).apply {
            // > 0: the game screen signs the Steam host in for this app before the runtime starts.
            putExtra(GameActivity.EXTRA_STEAM_APP_ID, steamApp)
            putExtra(GameActivity.EXTRA_STEAM_CLOUD_SAVES, cloudSaves)
            putExtra(GameActivity.EXTRA_GAME_ROOT, gameRoot)
            putExtra(GameActivity.EXTRA_GAME_ID, game.id)
            putExtra(GameActivity.EXTRA_PROFILE_ID, game.profileId)
            putExtra(GameActivity.EXTRA_ART, launchSplash.hasArt)
            putExtra(GameActivity.EXTRA_APP_BUNDLE, game.appDir)
            putExtra(GameActivity.EXTRA_EXE_PATH, exe.absolutePath)
            putExtra(GameActivity.EXTRA_DATA_DIR, dataDir.absolutePath)
            putExtra(GameActivity.EXTRA_LOG_PATH, logFile.absolutePath)
            putExtra(GameActivity.EXTRA_ALARM_SEC, if (dbg) setup.alarmSec else 0)
            putExtra(GameActivity.EXTRA_DEBUG_MODE, dbg)
            putExtra(GameActivity.EXTRA_DEBUG_LOG, dbg && setup.debugLog)
            putExtra(GameActivity.EXTRA_SHADER_DEBUG, dbg && setup.shaderDebug)
            putExtra(GameActivity.EXTRA_PSO_WARMUP_ONLY, psoWarmupOnly)
            val (_, w, h) = GameActivity.resolutionForHeight(setup.renderHeight)
            putExtra(GameActivity.EXTRA_RENDER_WIDTH, w)
            putExtra(GameActivity.EXTRA_RENDER_HEIGHT, h)
            putExtra(GameActivity.EXTRA_VK_DRIVER_DIR, driver?.dir?.absolutePath ?: "")
            putExtra(GameActivity.EXTRA_VK_DRIVER_LIB, driver?.libraryName ?: "")
            putExtra(GameActivity.EXTRA_TU_DEBUG, if (dbg) setup.tuDebugString() else "")
            putExtra(GameActivity.EXTRA_TU_AUTOTUNE, if (dbg && mesa) setup.tuAutotune else "")
            putExtra(GameActivity.EXTRA_IR3_DEBUG, if (dbg && mesa) setup.ir3Debug else "")
            val options = LaunchScript.launchOptions(setup.launchOptions)
            putExtra(GameActivity.EXTRA_PLAYER_ARGS, options.args.toTypedArray())
            // The later one of two variables of the same name wins: the debug tab's.
            val java = (GameProfiles.javaOptionsByItself(game.bundleId, GameSetup.DEVICE_RAM_MB) + " " +
                setup.javaOptions.lines().joinToString(" ") { it.trim() }).trim()
            val saving = listOfNotNull(setup.textureMaxSide().takeIf { it > 0 }?.let { "${RuntimeVars.TEXTURE_MAX}=$it" },
                if (setup.sparseHeaps()) "${RuntimeVars.SPARSE_HEAPS}=1" else null,
                if (setup.coldMemory()) "${RuntimeVars.COLD_MEMORY}=1" else null)
            val driverVars = if (GameProfiles.hangsWithLrz(game.bundleId)) listOf("${RuntimeVars.TURNIP_NOLRZ}=1") else emptyList()
            val env = saving + driverVars + options.env + (if (java.isEmpty()) emptyList() else listOf("_JAVA_OPTIONS=$java")) +
                (if (dbg) LogStorage.parseEnvVars(setup.envVars) else emptyList())
            putExtra(GameActivity.EXTRA_ENV_VARS, env.toTypedArray())
            putExtra(GameActivity.EXTRA_GPU_TURBO, live.gpuTurbo)
            putExtra(GameActivity.EXTRA_PERF_DIAG, dbg && setup.perfDiag)
            putExtra(GameActivity.EXTRA_GPU_BREADCRUMBS, dbg && setup.gpuBreadcrumbs)
            putExtra(GameActivity.EXTRA_SPLIT_DRAWS, if (dbg) setup.splitDraws else MachlatorJni.SPLIT_DRAWS_AUTO)
            putExtra(GameActivity.EXTRA_AB_FLAGS, if (dbg) setup.abFlags else 0)
            putExtra(GameActivity.EXTRA_LSFG_DLL, setup.lsfgDll().takeIf { it.exists() }?.absolutePath ?: "")
            putExtra(GameActivity.EXTRA_GAME_RAM_MB, setup.gameRamMb)
            putExtra(GameActivity.EXTRA_DISCORD_STUB, setup.discordStub)
            putExtra(GameActivity.EXTRA_STEAM_DRM_FREE, setup.steamDrmFree && steamApp == 0)
            putExtra(GameActivity.EXTRA_MAC_ADDRESS, if (setup.isAppStoreGame()) setup.macAddress else "")
            if (!psoWarmupOnly) relaunchArgs?.let { putExtra(GameActivity.EXTRA_GAME_ARGS, it) }
        }
        relaunchArgs = null  // the arguments, the shared HOME and the logs folder were for this one start
        relaunchDataDir = null
        relaunchLogDir = null
        launchOverride = null  // the next start asks again unless a choice is kept
        startingGame = true
        launchSplash.visibility = View.VISIBLE
        startActivity(intent)
        // No animation between this screen and the game's: the game screen opens on the same picture this one shows
        // now (its own LoadingView). With the system's animation, which only a start from the library's "Play" switched
        // off, a start from this page showed the loading picture coming up a second time, over itself (user,
        // 2026-12-10).
        @Suppress("DEPRECATION")  // acts on the start just made, on every Android version
        overridePendingTransition(0, 0)
        if (autostart) {
            // Started from the library's "Play": this page was never shown and is not kept behind the game. It goes
            // once the game screen covers it (onStop): until then it is what is on screen, with the start's picture.
            finishWhenCovered = true
        }
    }

    private var finishWhenCovered = false

    override fun onStop() {
        super.onStop()
        if (finishWhenCovered && !isFinishing) finish()
        // The game screen covers this page: the start's picture has done its work. Left on, it would be the first
        // thing seen on the way back from the game, before onResume takes it away.
        else if (startingGame && ::launchSplash.isInitialized) launchSplash.visibility = View.GONE
    }

    /** Opened by the library's "Play" to start the game at once (EXTRA_AUTOSTART). */
    private var autostart = false

    // ---------------------------------------------------------------- shader cache

    private fun dirSize(f: File): Long = f.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun clearCacheDialog() {
        val root = setup.shaderCacheDir()
        Thread {
            // Thousands of SPIR-V files: sizes are summed off the UI thread.
            val pso = File(root, "pso_library")
            val total = if (root.exists()) dirSize(root) else 0L
            val psoSize = if (pso.exists()) dirSize(pso) else 0L
            val items = arrayOf(
                str(R.string.compiled_cache_the_pso_library_stays, sizeText(total - psoSize)),
                str(R.string.everything_including_the_pso_library_shaders, sizeText(total)),
            )
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle(str(R.string.clear_the_shader_cache_the_game))
                    .setItems(items) { _, which -> clearShaderCache(keepPsoLibrary = which == 0) }
                    .setNegativeButton(str(R.string.cancel), null)
                    .show()
            }
        }.start()
    }

    private fun clearShaderCache(keepPsoLibrary: Boolean) {
        val root = setup.shaderCacheDir()
        Thread {
            // The light option keeps the PSO library (recorded states) and hot_pipelines.txt (the next run's
            // ir3 dump list): both are inputs, not compiled output.
            val ok = if (!root.exists()) true
            else if (keepPsoLibrary) {
                root.listFiles()?.filter { it.name != "pso_library" && it.name != "hot_pipelines.txt" }
                    ?.all { it.deleteRecursively() } ?: true
            } else root.deleteRecursively()
            runOnUiThread {
                Toast.makeText(this, if (ok) str(R.string.shader_cache_cleared) else str(R.string.some_cache_files_could_not_be),
                    Toast.LENGTH_SHORT).show()
                setup.lookAgain()
                page.update()
            }
        }.start()
    }

    // ---------------------------------------------------------------- activity results

    /** A control layout on its way to a file the player is picking, and what takes the text of a file they picked. */
    private var layoutExportText: String? = null
    private var onLayoutFile: ((String) -> Unit)? = null

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        if (!::page.isInitialized || saves.onResult(requestCode, uri) || logs.onResult(requestCode, uri)) return
        when (requestCode) {
            REQ_PICK_DRIVER -> {
                val app = applicationContext
                val id = game.id
                Components.installDriver(this, uri) { d -> if (d != null) chooseDriver(app, id, d.id) }
            }
            REQ_PICK_JRE -> {
                jreSelectedUri = uri
                jreSelectedName = queryDisplayName(uri)
                refreshImportJreDialog()
            }
            REQ_EXPORT_LAYOUT -> {
                val text = layoutExportText ?: return
                layoutExportText = null
                val ok = runCatching { contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } != null }.getOrDefault(false)
                Toast.makeText(this, if (ok) str(R.string.layout_saved) else str(R.string.could_not_write_the_file),
                    Toast.LENGTH_SHORT).show()
            }
            REQ_IMPORT_LAYOUT -> {
                // A layout is a few kilobytes; a file far larger than that is not one.
                val text = runCatching {
                    contentResolver.openInputStream(uri)?.use { s ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(65536)
                        while (out.size() <= (2 shl 20)) {
                            val n = s.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                        String(out.toByteArray())
                    }
                }.getOrNull()
                if (text == null) Toast.makeText(this, str(R.string.could_not_read_the_file), Toast.LENGTH_SHORT).show()
                else onLayoutFile?.invoke(text)
            }
        }
    }
}

/**
 * A game that quits and starts another app of its own: The Long Dark's Episode 5 build starts its WINTERMUTE build
 * (tld_dlc/wintermute/tld.app) with the chosen episode in its arguments (2026-12-12). The runtime writes the request to
 * <log folder>/[FILE_NAME] (the program's path, then one argument per line; spawn_prepare in game_runner.cpp); as the
 * game process ends, [handOver] gives it to the game page of the launcher's process ([MainActivity]), which waits for
 * that process to be gone and starts the app named, with the same HOME (on a Mac both run as the same user).
 */
object Relaunch {
    const val FILE_NAME = "machlator_relaunch"
    const val EXTRA_EXE = "relaunch_exe"
    const val EXTRA_ARGS = "relaunch_args"
    const val EXTRA_FROM = "relaunch_from"
    const val EXTRA_DATA_DIR = "relaunch_data_dir"
    const val EXTRA_LOG_DIR = "relaunch_log_dir"

    /** The data folder (HOME's parent) of the game running in this process: the app it starts gets the same one. */
    @Volatile var runningDataDir: String = ""

    /** Any thread of the game process. False when there is no request (or it cannot be read). */
    fun handOver(ctx: Context, file: File): Boolean {
        val lines = runCatching { file.readLines() }.getOrNull() ?: return false
        file.delete()
        val exe = lines.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        val intent = Intent(ctx, MainActivity::class.java)
            .putExtra(EXTRA_EXE, exe)
            .putExtra(EXTRA_ARGS, lines.drop(1).toTypedArray())
            .putExtra(EXTRA_FROM, GameLibrary.current?.id ?: "")
            .putExtra(EXTRA_DATA_DIR, runningDataDir)
            .putExtra(EXTRA_LOG_DIR, file.absoluteFile.parent ?: "")  // the request lies in the asking game's logs folder
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val start = {
            try {
                ctx.startActivity(intent)
                android.util.Log.i("MLR_RUN", "relaunch: the launcher starts $exe (${lines.size - 1} arguments)")
                true
            } catch (e: RuntimeException) {
                android.util.Log.w("MLR_RUN", "relaunch: $exe was not started: $e")
                false
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return start()
        // Started from the main thread, and waited for: the process ends right after this returns.
        val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = java.util.concurrent.CountDownLatch(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try { ok.set(start()) } finally { done.countDown() }
        }
        done.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return ok.get()
    }
}