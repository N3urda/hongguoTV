// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import com.hongguotv.core.*

/** Fetch off-thread, commit only on the UI thread while the original screen is active. */
internal class KidsCatalogPage(private val repository: ContentRepository) {
    private val all = linkedMapOf<String, Series>()
    private var next: Int? = 1
    val items get() = all.values.toList()
    fun allows(id: String) = id in all
    fun canLoadMore() = next != null

    fun reset() {
        all.clear()
        next = 1
    }

    fun request(): (() -> CatalogPage)? {
        val page = next ?: return null
        return { repository.kidsPage(page) }
    }

    fun append(result: CatalogPage) {
        val page = next ?: return
        result.items.filter(KidsCatalog::includes).forEach { if (it.id !in all) all[it.id] = it }
        next = if (result.hasMore && page < 100) page + 1 else null
    }
}
