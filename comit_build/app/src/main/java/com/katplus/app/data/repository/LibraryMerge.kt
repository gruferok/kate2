package com.katplus.app.data.repository

/**
 * Pure ordering rule for rewriting `library_tracks` after a VK refresh.
 *
 * `local:` imports exist ONLY in our Room library (VK has never heard of
 * them), so a VK snapshot can never contain them. Replacing the library with
 * the VK list alone silently deleted every imported file from the Library tab
 * on each refresh. They are kept first, in their current order, because the
 * importer puts fresh imports at the top; the VK list follows in VK order.
 */
object LibraryMerge {

    fun isLocalId(id: String): Boolean = id.startsWith("local:")

    /**
     * @param existingIds current `library_tracks` ids ordered by position
     * @param vkIds       the fresh VK library, in VK order
     * @param vkComplete  false when the VK sweep was cut short (failed page,
     *                    cap). The fetched head is then NOT proof that the
     *                    other rows were removed on VK, so every existing row
     *                    is kept (after the fetched ones, in its current
     *                    order) — new VK tracks still show up, nothing is lost.
     * @return final ordered, duplicate-free id list (index == new position)
     */
    fun merge(existingIds: List<String>, vkIds: List<String>, vkComplete: Boolean = true): List<String> {
        val out = LinkedHashSet<String>(existingIds.size + vkIds.size)
        for (id in existingIds) if (isLocalId(id)) out.add(id)
        for (id in vkIds) out.add(id)
        if (!vkComplete) out.addAll(existingIds)
        return out.toList()
    }
}
