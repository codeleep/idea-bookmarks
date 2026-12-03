package com.intellij.ide.bookmark

import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.util.xmlb.annotations.XCollection

class BookmarkMavenPath {
  var bookmarkId = ""
  var pomUrl = ""
  @get:XCollection val coordinates: MutableList<String> = mutableListOf()
}

class BookmarkProfilerFrame {
  var bookmarkId = ""
  var url = ""
  var snapshotSize: Long = -1
  var snapshotModified: Long = -1
  var metric = ""
  var thread = ""
  @get:XCollection val stack: MutableList<String> = mutableListOf()

  override fun toString() = "${stack.lastOrNull().orEmpty()} · $metric · $thread · ${url.substringAfterLast('/')}"
}

class BookmarkSpringRuntimeTarget {
  var bookmarkId = ""
  var configuration = ""
  var context = ""
}

interface BookmarkProfilerFrames {
  fun restore(project: Project, frame: BookmarkProfilerFrame)

  companion object {
    private val EP = ExtensionPointName.create<BookmarkProfilerFrames>("com.intellij.bookmarks.profilerFrames")
    fun get(): BookmarkProfilerFrames? = EP.extensionList.firstOrNull()
  }
}

interface BookmarkSpringRuntime {
  fun open(project: Project, bookmark: FileBookmark, previous: BookmarkSpringRuntimeTarget?,
           remember: (BookmarkSpringRuntimeTarget) -> Unit)

  companion object {
    private val EP = ExtensionPointName.create<BookmarkSpringRuntime>("com.intellij.bookmarks.springRuntime")
    fun get(): BookmarkSpringRuntime? = EP.extensionList.firstOrNull()
  }
}
