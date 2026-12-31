// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.ObservedSnapshot
import gg.ogzkl.musehand.core.command.RegionTargetKey
import gg.ogzkl.musehand.core.command.ScreenItem
import gg.ogzkl.musehand.core.command.ScreenSnapshot
import gg.ogzkl.musehand.core.command.ScreenText
import gg.ogzkl.musehand.core.command.TargetResolver
import gg.ogzkl.musehand.core.command.TreeSignature
import gg.ogzkl.musehand.core.command.readEvidence
import kotlin.math.abs

internal data class SearchCandidate(
    val item: ScreenItem,
    val section: String?,
    val disambiguator: String?,
)

internal data class TransitionOrigin(
    val pkg: String?,
    val window: Int,
    val structural: Int,
    val signature: Int,
    val sourceItem: RegionTargetKey,
)

internal sealed class IdentityVerdict {
    data class Unique(val candidate: SearchCandidate) : IdentityVerdict()
    data class Ambiguous(
        val reason: String,
        val candidates: List<SearchCandidate>,
    ) : IdentityVerdict() {
        val sections: List<String>
            get() = candidates.mapNotNull { it.section }.distinct()
    }
}

/** Resolves business identity context (section + subtitle) for search candidates and verifies real transitions (#15). */
internal object SearchIdentity {
    private val sectionHeaders = setOf(
        "联系人", "通讯录", "好友", "群聊", "群组", "聊天记录", "消息记录",
        "公众号", "服务号", "视频号", "官方账号", "最常使用", "小程序", "功能",
        "contacts", "people", "groups", "group chats", "chat history", "messages", "official accounts",
        "搜索历史", "历史", "search history", "最近搜索", "历史搜索",
        "recent searches", "热门搜索", "猜你想搜", "大家都在搜", "搜索建议", "相关搜索",
    )
    private val chatHistorySections = setOf("聊天记录", "消息记录", "chat history", "messages")
    private val expandPrompts = listOf(
        "查看更多联系人", "更多联系人", "查看更多群聊", "更多群聊",
        "查看更多聊天记录", "展开更多", "view more contacts", "more contacts", "see more",
    )

    fun resolveCandidate(snap: ScreenSnapshot, item: ScreenItem): SearchCandidate {
        val section = nearestSectionAbove(snap, item)
        val disambiguator = findDisambiguator(snap, item, section)
        return SearchCandidate(item, section, disambiguator)
    }

    fun assess(snap: ScreenSnapshot, found: List<ScreenItem>, contactRequired: Boolean = false): IdentityVerdict {
        val distinct = found.distinctBy { listOf(it.left.toInt(), it.top.toInt(), it.right.toInt(), it.bottom.toInt(), it.row, it.listKey) }
        val candidates = distinct.map { resolveCandidate(snap, it) }
        if (candidates.size > 1) {
            val mixedSections = candidates.mapNotNull { it.section }.distinct().size > 1
            val reason = if (mixedSections) "cross_section_ambiguity" else "multiple_candidates"
            return IdentityVerdict.Ambiguous(reason, candidates)
        }
        val single = candidates.singleOrNull()
            ?: return IdentityVerdict.Ambiguous("no_candidate", emptyList())
        if (single.section != null && ScreenText.fold(single.section) in chatHistorySections) {
            return IdentityVerdict.Ambiguous("chat_history_only", candidates)
        }
        if (contactRequired && single.section?.let(ScreenText::fold) !in setOf("联系人", "通讯录", "好友", "contacts", "people")) {
            return IdentityVerdict.Ambiguous("contact_section_unproven", candidates)
        }
        if (hasRelevantExpandPrompt(snap, single)) {
            return IdentityVerdict.Ambiguous("truncated_candidates", candidates)
        }
        return IdentityVerdict.Unique(single)
    }

    fun hasTransitioned(
        origin: TransitionOrigin,
        obs: ObservedSnapshot,
        labels: List<String>,
        activePackage: String?,
    ): Boolean {
        val snap = obs.snap
        if (obs.pkg != origin.pkg || obs.pkg != activePackage) return false
        if (obs.structural == origin.structural && TreeSignature.of(snap) == origin.signature) return false
        val matched = (if (labels.any { it.startsWith("id:") }) {
            TargetResolver.matchSelectors(snap, labels, activePackage)
        } else {
            ScreenText.exactMatches(snap.readEvidence(activePackage), labels)
        }).filter { !it.editable && !it.hint && !it.password }
        if (matched.isEmpty()) return false
        if (snap.items.any { !it.editable && origin.sourceItem.sameCandidate(RegionTargetKey.of(it, obs.pkg, obs.windowAfter)) }) return false
        return true
    }

    private fun nearestSectionAbove(snap: ScreenSnapshot, item: ScreenItem): String? {
        var best: ScreenItem? = null
        for (other in snap.items) {
            if (other === item || other.editable || other.password || other.text.isBlank()) continue
            if (other.app != null && item.app != null && other.app != item.app) continue
            if (other.windowId != null && item.windowId != null && other.windowId != item.windowId) continue
            if (other.bottom > item.top + 4.0) continue
            val folded = ScreenText.fold(other.text)
            if (folded !in sectionHeaders) continue
            if (best == null || other.bottom > best.bottom) best = other
        }
        return best?.text?.trim()
    }

    private fun findDisambiguator(snap: ScreenSnapshot, item: ScreenItem, section: String?): String? {
        val sectionFolded = section?.let(ScreenText::fold)
        val itemFolded = ScreenText.fold(item.text)
        val peers = snap.items.filter { other ->
            if (other === item || other.editable || other.password || other.hint || other.text.isBlank()) return@filter false
            if (other.app != null && item.app != null && other.app != item.app) return@filter false
            if (other.windowId != null && item.windowId != null && other.windowId != item.windowId) return@filter false
            val folded = ScreenText.fold(other.text)
            if (folded == itemFolded || folded == sectionFolded || folded in sectionHeaders) return@filter false
            val sameIndexedRow = item.listKey != null && other.listKey == item.listKey && item.row != null && other.row == item.row
            val sameVisualRow = abs(other.centerY - item.centerY) <= 28.0 &&
                (other.left >= item.right - 8.0 || other.top >= item.bottom - 6.0 && other.bottom <= item.bottom + 44.0)
            val subtitleBelow = other.top >= item.top && other.top <= item.bottom + 36.0 &&
                other.left < item.right && other.right > item.left
            sameIndexedRow || sameVisualRow || subtitleBelow
        }
        return peers.minByOrNull { abs(it.centerY - item.centerY) }?.text?.trim()
    }

    private fun hasRelevantExpandPrompt(snap: ScreenSnapshot, candidate: SearchCandidate): Boolean {
        val item = candidate.item
        return snap.items.any { other ->
            if (other === item || other.editable || other.text.isBlank()) return@any false
            if (other.app != null && item.app != null && other.app != item.app) return@any false
            if (other.windowId != null && item.windowId != null && other.windowId != item.windowId) return@any false
            if (other.top < item.top - 4.0) return@any false
            val folded = ScreenText.fold(other.text)
            expandPrompts.any { folded.contains(ScreenText.fold(it)) }
        }
    }
}