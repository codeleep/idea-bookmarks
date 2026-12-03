package com.intellij.ide.bookmark.diagram.database

import com.intellij.database.psi.DbPsiFacade
import com.intellij.database.vfs.DatabaseVirtualFileSystem
import com.intellij.database.psi.DbElement
import com.intellij.diagram.DiagramDataKeys
import com.intellij.diagram.DiagramProvider
import com.intellij.diagram.util.DiagramSelectionService
import com.intellij.ide.bookmark.Bookmark
import com.intellij.ide.bookmark.BookmarkDiagramSupport
import com.intellij.ide.bookmark.BookmarkNativeObject
import com.intellij.ide.bookmark.BookmarksManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.uml.core.actions.ShowDiagram

class BookmarkDatabaseDiagrams : BookmarkDiagramSupport {
  override fun canOpenObjectDiagram(bookmark: Bookmark): Boolean =
    isDatabaseBookmark(bookmark) && databaseProvider() != null

  override fun openObjectDiagram(project: Project, bookmark: Bookmark) {
    val provider = databaseProvider() ?: return
    if (!isDatabaseBookmark(bookmark)) return
    val location = bookmark.attributes["url"]?.let(DatabaseVirtualFileSystem::parseUrl) ?: return
    val element = ReadAction.compute<DbElement?, RuntimeException> {
      val dataSource = DbPsiFacade.getInstance(project).findDataSource(location.dataSourceId) ?: return@compute null
      (if (location.path == null) dataSource else dataSource.findElement(location.path))?.takeIf { it.isValid }
    }
    if (element == null) {
      Messages.showInfoMessage(project, "请重新连接或选择这张表所属的数据源。", "数据库 ER 图")
      return
    }
    val context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(CommonDataKeys.PSI_ELEMENT, element).build()
    val action = object : ShowDiagram() {
      override fun getForcedProvider() = provider
      override fun findInDataContext(provider: DiagramProvider<*>, context: DataContext): Any? = context.getData(CommonDataKeys.PSI_ELEMENT)
    }
    ActionUtil.invokeAction(action, context, "Bookmarks.DatabaseDiagram", null, null)
  }

  override fun isObjectDiagram(context: DataContext): Boolean =
    context.getData(DiagramDataKeys.BUILDER)?.provider?.id == "DATABASE"

  override fun selectedObjects(project: Project, context: DataContext): List<BookmarkNativeObject>? {
    val builder = context.getData(DiagramDataKeys.BUILDER)?.takeIf { it.provider.id == "DATABASE" } ?: return null
    val manager = BookmarksManager.getInstance(project) ?: return emptyList()
    return DiagramSelectionService.getInstance().getSelectedNodes(builder).mapNotNull { node ->
      val element = node.identifyingElement as? DbElement ?: return@mapNotNull null
      val bookmark = manager.createBookmark(element)?.takeIf(::isDatabaseBookmark) ?: return@mapNotNull null
      val path = bookmark.attributes["url"]?.let(DatabaseVirtualFileSystem::parseUrl)?.path
      BookmarkNativeObject(bookmark, path?.toString() ?: node.presentableTitle.toString())
    }
  }

  private fun isDatabaseBookmark(bookmark: Bookmark): Boolean =
    bookmark.provider.javaClass.name == "com.intellij.database.impl.bookmarks.DbBookmarkProvider"

  private fun databaseProvider(): DiagramProvider<DbElement>? = DiagramProvider.findByID("DATABASE")
}
