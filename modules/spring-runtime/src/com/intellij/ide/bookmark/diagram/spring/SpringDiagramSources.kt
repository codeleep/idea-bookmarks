package com.intellij.ide.bookmark.diagram.spring

import com.intellij.diagram.DiagramDataKeys
import com.intellij.diagram.util.DiagramSelectionService
import com.intellij.ide.bookmark.BookmarkDiagramSupport
import com.intellij.ide.bookmark.BookmarkSourceNavigation
import com.intellij.ide.bookmark.DiagramSourceSelection
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.spring.diagrams.perspectives.beans.SpringElementWrapper
import com.intellij.spring.model.SpringBeanPointer

class SpringDiagramSources : BookmarkDiagramSupport {
  override fun selectedSources(project: Project, context: DataContext): DiagramSourceSelection? {
    val builder = context.getData(DiagramDataKeys.BUILDER)?.takeIf { it.provider.id == "SPRING" } ?: return null
    val sources = DiagramSelectionService.getInstance().getSelectedNodes(builder).map { node ->
      val objectInGraph = node.identifyingElement
      val element = (objectInGraph as? SpringElementWrapper<*>)?.wrapped ?: objectInGraph
      when (element) {
        is PsiElement -> element.navigationElement
        is SpringBeanPointer<*> -> element.psiElement?.navigationElement
        else -> null
      }
    }
    return DiagramSourceSelection(BookmarkSourceNavigation.declarations(project, sources), null)
  }
}
