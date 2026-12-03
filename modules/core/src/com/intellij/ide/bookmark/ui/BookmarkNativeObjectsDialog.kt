package com.intellij.ide.bookmark.ui

import com.intellij.ide.bookmark.BookmarkNativeObject
import com.intellij.ide.bookmark.BookmarkNativeObjects
import com.intellij.ide.bookmark.BookmarksManagerImpl
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBList
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

class BookmarkNativeObjectsDialog(
  private val project: Project,
  private val manager: BookmarksManagerImpl,
  objects: List<BookmarkNativeObject>,
  preferredGroupId: String?,
) : DialogWrapper(project, true) {
  private val expected = manager.captureForExchange()
  private val revision = manager.stateModificationCount
  private val groups = ComboBox(groupChoices(expected).toTypedArray())
  private val objectsList = JBList(objects).apply {
    if (objects.isNotEmpty()) setSelectionInterval(0, objects.lastIndex)
  }

  init {
    title = "收录数据库对象"
    setOKButtonText("加入分组")
    val target = preferredGroupId ?: expected.groups.firstOrNull { it.isDefault }?.id
    for (i in 0 until groups.itemCount) if (groups.getItemAt(i).id == target) groups.selectedIndex = i
    objectsList.addListSelectionListener { setOKActionEnabled(groups.itemCount > 0 && !objectsList.isSelectionEmpty) }
    init()
    setOKActionEnabled(groups.itemCount > 0 && !objectsList.isSelectionEmpty)
  }

  override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, 8)).apply {
    preferredSize = Dimension(600, 300)
    add(groups, BorderLayout.NORTH)
    add(ScrollPaneFactory.createScrollPane(objectsList), BorderLayout.CENTER)
  }

  override fun doOKAction() {
    val group = groups.selectedItem as? BookmarkChoice ?: return
    try {
      ReadAction.compute<Any, RuntimeException> {
        BookmarkNativeObjects.add(manager, expected, revision, group.id, objectsList.selectedValuesList)
      }
      super.doOKAction()
    } catch (failure: IllegalArgumentException) {
      Messages.showErrorDialog(project, failure.message.orEmpty(), title)
    } catch (failure: IllegalStateException) {
      Messages.showErrorDialog(project, failure.message.orEmpty(), title)
    }
  }
}
