package local.s20.smsdispatch

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource as str
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature
import kotlinx.coroutines.launch

internal enum class Page(val title: Int, val icon: ImageVector) {
    HOME(R.string.home, Icons.Outlined.Home),
    INBOX(R.string.inbox, Symbols.inbox),
    SEND(R.string.send, Symbols.send),
    SETTINGS(R.string.settings, Icons.Outlined.Settings),
    HELP(R.string.help, Symbols.book),
    HISTORY(R.string.history, Symbols.pulse),
}

internal data class Screen(
    val model: GatewayViewModel, val plan: ProfileState, val device: DeviceState,
    val operation: ScreenOperation, val actions: MainActivity, val navigate: (Page) -> Unit,
    val edit: (Template) -> Unit,
) {
    val ready get() = !operation.busy
}

@Composable
internal fun GatewayScreen(
    model: GatewayViewModel, profile: ProfileState, device: DeviceState, operation: ScreenOperation,
    activity: MainActivity, hinge: FoldingFeature?,
) {
    // Drawer items are peers. Only links within a screen have a parent to return to.
    var path by rememberSaveable { mutableStateOf(listOf(Page.HOME)) }
    var editing by rememberSaveable { mutableStateOf<Template?>(null) }
    val page = path.last()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    fun visit(next: List<Page>) {
        focus.clearFocus()
        model.dismissFeedback()
        path = next
    }
    fun back() {
        if (path.size > 1) visit(path.dropLast(1))
    }
    val choose: (Page) -> Unit = { destination ->
        visit(listOf(destination))
        scope.launch { drawer.close() }
    }
    val screen = Screen(model, profile, device, operation, activity, navigate = { dest ->
        val existing = path.indexOf(dest)
        visit(if (existing < 0) path + dest else path.take(existing + 1))
    }, edit = { model.dismissFeedback(); editing = it })
    BackHandler(path.size > 1 && drawer.isClosed && editing == null) { back() }
    Surface(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val bounds = hinge?.bounds
            val vertical = hinge?.orientation == FoldingFeature.Orientation.VERTICAL
            val density = LocalDensity.current
            val left = with(density) { (bounds?.left ?: 0).toDp() }
            val right = with(density) { (bounds?.right ?: 0).toDp() }
            val top = with(density) { (bounds?.top ?: 0).toDp() }
            val bottom = with(density) { (bounds?.bottom ?: 0).toDp() }
            val split = vertical && left >= 220.dp && maxWidth - right >= 300.dp
            val wide = split || (bounds == null && maxWidth >= 840.dp)
            val pane = when {
                bounds == null || split -> Modifier
                vertical && left >= maxWidth - right -> Modifier.absolutePadding(right = (maxWidth - left).coerceAtLeast(0.dp))
                vertical -> Modifier.absolutePadding(left = right)
                top >= maxHeight - bottom -> Modifier.padding(bottom = (maxHeight - top).coerceAtLeast(0.dp))
                else -> Modifier.padding(top = bottom)
            }
            val content: @Composable () -> Unit = {
                Box(Modifier.fillMaxSize()) {
                    PageContent(path, screen, if (wide) null else ({ scope.launch { drawer.open() } }), ::back)
                    AnimatedVisibility(editing != null,
                        enter = slideInHorizontally(tween(280)) { it / 4 } + fadeIn(tween(180)),
                        exit = slideOutHorizontally(tween(220)) { it / 4 } + fadeOut(tween(160))) {
                        val template = remember { checkNotNull(editing) }
                        TemplateEditor(screen, template) { editing = null }
                    }
                }
            }
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    DrawerMenu(page, choose, Modifier.width(if (split) left else 262.dp), enabled = editing == null)
                    if (split) Spacer(Modifier.width(right - left))
                    Box(Modifier.weight(1f)) { content() }
                }
            } else {
                ModalNavigationDrawer(
                    drawerState = drawer, gesturesEnabled = editing == null,
                    modifier = pane.fillMaxSize(),
                    drawerContent = {
                        ModalDrawerSheet(Modifier.widthIn(max = 312.dp), windowInsets = WindowInsets(0),
                            drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLowest) {
                            DrawerMenu(page, choose)
                        }
                    }, content = content,
                )
                BackHandler(drawer.currentValue != DrawerValue.Closed || drawer.targetValue == DrawerValue.Open) {
                    scope.launch { drawer.close() }
                }
            }
        }
    }
}

@Composable
private fun DrawerMenu(page: Page, choose: (Page) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Surface(modifier.fillMaxHeight(), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
        Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 26.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(13.dp)) {
                Icon(painterResource(R.drawable.ic_launcher), null, Modifier.size(44.dp), tint = Color.Unspecified)
                Column {
                    Text("Castorice", style = MaterialTheme.typography.titleLarge)
                    Caption(str(R.string.app_bar) + "  ·  v" + BuildConfig.VERSION_NAME)
                }
            }
            Page.entries.forEach { dest ->
                if (dest == Page.SETTINGS) HorizontalDivider(Modifier.padding(horizontal = 14.dp, vertical = 9.dp))
                val selected = page == dest
                val tint by animateColorAsState(if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant, tween(170), label = "drawer icon")
                NavigationDrawerItem(
                    label = { Text(str(dest.title), style = MaterialTheme.typography.titleMedium) },
                    icon = { Icon(dest.icon, null, tint = tint) },
                    selected = selected, onClick = { if (enabled) choose(dest) },
                    shape = MaterialTheme.shapes.medium, modifier = Modifier.testTag("nav_${dest.name}"),
                )
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun PageContent(path: List<Page>, screen: Screen, menu: (() -> Unit)?, back: () -> Unit) {
    val page = path.last()
    val snack = remember { SnackbarHostState() }
    val feedback = screen.operation.feedback
    val message = feedback?.let { it.count?.let { n -> str(it.message, n) } ?: str(it.message) }
    LaunchedEffect(feedback) {
        snack.currentSnackbarData?.dismiss()
        if (message != null && screen.ready) {
            snack.showSnackbar(message, withDismissAction = true, duration = SnackbarDuration.Short)
            screen.model.dismissFeedback()
        }
    }
    Scaffold(Modifier.safeDrawingPadding().imePadding(), contentWindowInsets = WindowInsets(0),
        snackbarHost = { SnackbarHost(snack) },
        topBar = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (path.size > 1) IconButton(back, Modifier.testTag("back")) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, str(R.string.back))
                } else if (menu != null) IconButton(menu, Modifier.testTag("open_drawer")) {
                    Icon(Icons.Outlined.Menu, str(R.string.menu))
                }
                AnimatedContent(page, Modifier.weight(1f).padding(horizontal = 8.dp),
                    transitionSpec = { fadeIn(tween(150, 60)) togetherWith fadeOut(tween(90)) },
                    label = "title") {
                    Text(str(it.title), style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.semantics { heading() })
                }
                if (page == Page.HOME) RefreshButton(screen)
            }
        },
    ) { insets ->
        val saved = rememberSaveableStateHolder()
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            AnimatedContent(path, Modifier.fillMaxSize(), contentKey = { it.last() }, label = "destination",
                transitionSpec = {
                    val direction = targetState.size.compareTo(initialState.size)
                    val enter = if (direction == 0) slideInVertically(tween(240)) { 26 }
                        else slideInHorizontally(tween(270)) { direction * it / 5 }
                    val leave = slideOutHorizontally(tween(190)) { -direction * it / 10 }
                    (enter + fadeIn(tween(180, 45))) togetherWith (leave + fadeOut(tween(115)))
                },
            ) { route ->
                val current = route.last()
                saved.SaveableStateProvider(current.name) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        val width = Modifier.widthIn(max = 680.dp).fillMaxWidth().testTag("page_${current.name}")
                        if (current == Page.HISTORY) {
                            HistoryPage(screen, width)
                        } else {
                            Column(width.verticalScroll(rememberScrollState())
                                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 30.dp),
                                verticalArrangement = Arrangement.spacedBy(18.dp)) {
                                when (current) {
                                    Page.HOME -> HomePage(screen)
                                    Page.INBOX -> ChannelPage(screen, true)
                                    Page.SEND -> ChannelPage(screen, false)
                                    Page.SETTINGS -> SettingsPage(screen)
                                    Page.HELP -> HelpPage(screen)
                                    Page.HISTORY -> Unit
                                }
                            }
                        }
                    }
                }
            }
            AnimatedVisibility(screen.operation.busy, enter = fadeIn(), exit = fadeOut()) {
                LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp).clip(MaterialTheme.shapes.small))
            }
        }
    }
}

@Composable
private fun RefreshButton(screen: Screen) {
    var turns by remember { mutableIntStateOf(0) }
    val angle by animateFloatAsState(turns * 360f, tween(570, easing = FastOutSlowInEasing), label = "refresh")
    IconButton(onClick = { turns++; screen.model.reconnect() }, enabled = angle == turns * 360f && screen.ready) {
        Icon(Icons.Outlined.Refresh, str(R.string.reconnect), Modifier.rotate(angle))
    }
}
