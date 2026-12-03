package com.intellij.ide.bookmark

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import java.awt.Component

/** Implemented only by modules whose native diagram dependencies are present. */
interface BookmarkDiagramSupport {
  fun isClassDiagramAvailable(): Boolean = false

  fun openClassDiagram(request: RouteDiagramRequest, opened: () -> Unit, selected: (String) -> Unit): RouteDiagramSession =
    error("原生类图不可用")

  fun canOpenObjectDiagram(bookmark: Bookmark): Boolean = false

  fun openObjectDiagram(project: Project, bookmark: Bookmark) = Unit

  fun isObjectDiagram(context: DataContext): Boolean = false

  fun selectedObjects(project: Project, context: DataContext): List<BookmarkNativeObject>? = null

  fun hasDiagramContext(context: DataContext): Boolean = false

  fun hasProvider(id: String): Boolean = false

  fun springSourceElement(project: Project, bookmark: FileBookmark): PsiElement? = null

  fun isServicesDiagram(context: DataContext): Boolean = false

  fun findServiceRequests(project: Project, context: DataContext) = Unit

  /** A non-null result belongs to this graph, even if none of its nodes can be collected. */
  fun selectedSources(project: Project, context: DataContext): DiagramSourceSelection? = null

  companion object {
    private val EP = ExtensionPointName.create<BookmarkDiagramSupport>("com.intellij.bookmarks.diagramSupport")

    fun classDiagram(): BookmarkDiagramSupport? = EP.extensionList.firstOrNull { it.isClassDiagramAvailable() }

    fun hasDiagramContext(context: DataContext): Boolean = EP.extensionList.any { it.hasDiagramContext(context) }

    fun hasProvider(id: String): Boolean = EP.extensionList.any { it.hasProvider(id) }

    fun springSource(project: Project, bookmark: FileBookmark): PsiElement? =
      EP.extensionList.firstNotNullOfOrNull { it.springSourceElement(project, bookmark) }

    fun objectDiagram(bookmark: Bookmark): BookmarkDiagramSupport? = EP.extensionList.firstOrNull { it.canOpenObjectDiagram(bookmark) }

    fun objectDiagram(context: DataContext): BookmarkDiagramSupport? = EP.extensionList.firstOrNull { it.isObjectDiagram(context) }

    fun servicesDiagram(context: DataContext): BookmarkDiagramSupport? = EP.extensionList.firstOrNull { it.isServicesDiagram(context) }

    fun selectedSources(project: Project, context: DataContext): DiagramSourceSelection? =
      EP.extensionList.firstNotNullOfOrNull { it.selectedSources(project, context) }
  }
}

data class RouteDiagramRequest(
  val project: Project,
  val component: Component,
  val groupId: String,
  val rootId: String,
  val currentId: String,
  val follow: Boolean,
  val bookmarks: Map<String, FileBookmark>,
)

interface RouteDiagramSession : Disposable {
  fun focus(bookmarkId: String, follow: Boolean)
}

data class DiagramSourceSelection(val selection: BookmarkSourceNavigation.Selection, val groupId: String?)
