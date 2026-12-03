package com.intellij.ide.bookmark

import java.util.UUID

data class BookmarkNativeObject(val bookmark: Bookmark, val label: String) {
  override fun toString() = label
}

/** Keeps native provider attributes and uses the normal compare, backup and restore cycle. */
object BookmarkNativeObjects {
  fun add(
    manager: BookmarksManagerImpl,
    expected: ManagerState,
    revision: Long,
    groupId: String,
    objects: List<BookmarkNativeObject>,
  ): BookmarkSourceNavigation.Addition {
    require(objects.isNotEmpty() && objects.size <= BookmarkSourceNavigation.MAX_SELECTION) { "请选择要收录的对象" }
    check(!manager.isRestoringBookmarks() && manager.stateModificationCount == revision &&
          BookmarkExchange.toJson(manager.captureForExchange(), null) == BookmarkExchange.toJson(expected, null)) {
      "书签或分支已变化，请重新选择"
    }
    val proposed = BookmarkExchange.copy(expected)
    val group = proposed.groups.singleOrNull { it.id == groupId } ?: error("目标分组已变化")
    val records = proposed.bookmarks.associateBy { it.provider to it.attributes.toMap() }.toMutableMap()
    var created = 0
    var references = 0
    val ids = objects.map { item ->
      val bookmark = item.bookmark
      check(bookmark.canNavigate()) { "对象已无法定位，请重新选择" }
      val provider = bookmark.provider.javaClass.name
      val attributes = bookmark.attributes.toMap()
      val record = records.getOrPut(provider to attributes) {
        BookmarkState().also {
          it.id = UUID.randomUUID().toString()
          it.provider = provider
          it.attributes.putAll(attributes)
          it.type = BookmarkType.DEFAULT
          it.description = item.label
          proposed.bookmarks.add(it)
          created++
        }
      }
      val id = requireNotNull(record.id)
      if (id !in group.bookmarkIds) {
        group.bookmarkIds.add(id)
        references++
      }
      id
    }.distinct()
    val backup = if (references != 0) manager.applyExchange(expected, revision, proposed) else null
    return BookmarkSourceNavigation.Addition(ids, created, references, backup)
  }
}
