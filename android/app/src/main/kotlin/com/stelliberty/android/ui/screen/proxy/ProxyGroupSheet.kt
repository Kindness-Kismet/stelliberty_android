package com.stelliberty.android.ui.screen.proxy

import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stelliberty.android.R
import com.stelliberty.android.ui.icon.AppIcons
import com.stelliberty.android.ui.theme.StatusColors
import com.stelliberty.android.ui.util.TestTags
import com.stelliberty.android.ui.util.sheetContentSafePadding
import com.stelliberty.android.viewmodel.ProxyGroupUi
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.toPersistentList
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.LocalDismissState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowBottomSheet

@Composable
internal fun ProxyGroupSheet(
    group: ProxyGroupUi?,
    isTesting: Boolean,
    testingNodes: ImmutableSet<String>,
    sortOption: Int,
    hideUnavailable: Boolean,
    singleColumnProgress: State<Float>,
    onTestGroupDelay: (String) -> Unit,
    onTestNodeDelay: (String) -> Unit,
    onSelect: (String, String) -> Unit,
    onUnfix: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // 关闭动画期间保留最后一份快照，退场完成后再清空搜索词与缓存组。
    var cachedGroup by remember { mutableStateOf<ProxyGroupUi?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    if (group != null) {
        if (cachedGroup?.name != group.name) query = ""
        cachedGroup = group
    }
    val displayGroup = group ?: cachedGroup
    val show = group != null

    WindowBottomSheet(
        show = show,
        title = displayGroup?.name.orEmpty(),
        onDismissRequest = onDismiss,
        onDismissFinished = {
            if (!show) {
                cachedGroup = null
                query = ""
            }
        },
        startAction = {
            val current = displayGroup
            val canTest = current != null && current.all.isNotEmpty() && !isTesting
            IconButton(
                onClick = { current?.let { onTestGroupDelay(it.name) } },
                enabled = canTest,
                modifier = Modifier.testTag(TestTags.Proxy.SHEET_TEST_DELAY),
            ) {
                Icon(
                    imageVector = AppIcons.TestDelay,
                    contentDescription = stringResource(R.string.proxy_test_group_delay),
                    tint = if (canTest) MiuixTheme.colorScheme.onBackground
                    else MiuixTheme.colorScheme.disabledOnSecondaryVariant,
                )
            }
        },
        endAction = {
            val dismiss = LocalDismissState.current
            IconButton(onClick = { dismiss?.invoke() }) {
                Icon(
                    imageVector = AppIcons.Close,
                    contentDescription = stringResource(R.string.common_close),
                    tint = MiuixTheme.colorScheme.onBackground,
                )
            }
        },
    ) {
        val current = displayGroup ?: return@WindowBottomSheet
        val listState = rememberLazyListState()
        LaunchedEffect(current.name, query) {
            listState.scrollToItem(0)
        }
        val relevantDelays = current.delays.takeIf { hideUnavailable || sortOption / 2 == 2 }
        val rows = remember(current.all, current.nodeTypes, relevantDelays, query, sortOption, hideUnavailable) {
            val trimmed = query.trim()
            val nodes = current.all.filter { name ->
                (!hideUnavailable || (current.delays[name] ?: 0) >= 0) &&
                    (trimmed.isEmpty() ||
                        name.contains(trimmed, ignoreCase = true) ||
                        current.nodeTypes[name]?.contains(trimmed, ignoreCase = true) == true)
            }
            sortNodes(nodes, current.delays, sortOption)
                .chunked(2)
                .map { it.toPersistentList() }
                .toPersistentList()
        }
        val availableCount = remember(current.delays) {
            current.delays.values.count { it > 0 }
        }
        val summary = listOf(
            current.type,
            current.now,
            stringResource(R.string.proxy_node_count, availableCount, current.all.size),
        ).filter { it.isNotEmpty() }.joinToString(" · ")
        val nodeCardColor = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.04f)

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .sheetContentSafePadding()
                .heightIn(min = 240.dp)
                .testTag(TestTags.Proxy.GROUP_SHEET),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = summary,
                    modifier = Modifier.weight(1f),
                    fontSize = 13.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (current.isFixed) {
                    Spacer(Modifier.width(8.dp))
                    IconButton(
                        onClick = { onUnfix(current.name) },
                        modifier = Modifier
                            .size(32.dp)
                            .testTag(TestTags.Proxy.groupUnfix(current.name)),
                    ) {
                        Icon(
                            imageVector = AppIcons.Unpin,
                            contentDescription = stringResource(R.string.proxy_unfix),
                            modifier = Modifier.size(18.dp),
                            tint = StatusColors.warning,
                        )
                    }
                }
            }

            TextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
                    .testTag(TestTags.Proxy.SHEET_SEARCH_FIELD),
                label = stringResource(R.string.proxy_search_nodes),
                useLabelAsPlaceholder = true,
                singleLine = true,
                leadingIcon = {
                    Icon(
                        imageVector = AppIcons.Search,
                        contentDescription = null,
                        modifier = Modifier
                            .padding(start = 14.dp, end = 6.dp)
                            .size(18.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        Icon(
                            imageVector = AppIcons.SearchCleanup,
                            contentDescription = stringResource(R.string.common_clear),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier
                                .padding(start = 6.dp, end = 12.dp)
                                .size(20.dp)
                                .squircleClip(10.dp)
                                .clickable(role = Role.Button) { query = "" }
                                .testTag(TestTags.Proxy.SHEET_SEARCH_CLEAR),
                        )
                    }
                } else {
                    null
                },
            )

            if (rows.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 140.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.proxy_no_matching_nodes),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        fontSize = 13.sp,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    contentPadding = PaddingValues(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(
                        count = rows.size,
                        key = { index -> "sheet:${current.name}:$index" },
                        contentType = { "nodes" },
                    ) { index ->
                        ProxyNodeRow(
                            row = rows[index],
                            group = current,
                            singleColumnProgress = singleColumnProgress,
                            testingNodes = testingNodes,
                            cardColor = nodeCardColor,
                            onTestNodeDelay = onTestNodeDelay,
                            onSelect = { node -> onSelect(current.name, node) },
                            modifier = Modifier.animateItem(
                                fadeInSpec = tween(150),
                                fadeOutSpec = null,
                                placementSpec = tween(180),
                            ),
                        )
                    }
                }
            }
        }
    }
}
