package com.jack.ai.ui

import android.os.Bundle
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jack.ai.data.Conversation

/** 切换对话或离开前把最后一次改动收好，不必等到系统销毁页面。 */
@Composable
internal fun SaveOnLeave(key: String?, save: () -> Unit) {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, key) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) save() }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            save()
        }
    }
}

/** 只记用户主动上翻的位置。消息增加或压缩线移动后，用消息编号重新找行号。 */
internal class ChatPositions {
    private val positions = linkedMapOf<String, Pair<String, Int>>()

    fun leave(id: String, list: LazyListState, following: Boolean) {
        if (following) {
            positions.remove(id)
            return
        }
        val top = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex } ?: return
        val key = top.key as? String ?: return
        positions.remove(id)
        positions[id] = key to list.firstVisibleItemScrollOffset
        if (positions.size > 20) positions.remove(positions.keys.first())
    }

    fun find(conv: Conversation): Pair<Int, Int>? {
        val (key, offset) = positions[conv.id] ?: return null
        val index = messageItemIndex(conv, key, separators = true)
        return if (index < 0) null else index to offset
    }

    // 系统回收时只保留眼前这一条，不存消息文字或整个列表。
    fun save(id: String?, out: Bundle) {
        val (key, offset) = positions[id] ?: return
        out.putString("kavi.row", key)
        out.putInt("kavi.offset", offset)
    }

    fun restore(id: String?, saved: Bundle) {
        if (id == null) return
        val key = saved.getString("kavi.row") ?: return
        positions[id] = key to saved.getInt("kavi.offset")
    }
}
