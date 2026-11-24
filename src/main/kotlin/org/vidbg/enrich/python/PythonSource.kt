package org.vidbg.enrich.python

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectLocator
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.xdebugger.frame.XStackFrame
import com.jetbrains.python.psi.PyFile
import com.jetbrains.python.psi.PyFunction
import com.jetbrains.python.psi.PyGlobalStatement
import org.vidbg.enrich.GlobalDeclaration
import org.vidbg.enrich.Storage

/**
 * What the Python plugin's PSI tells of a frame's source — where it's installed. PyCharm's DAP
 * debugger ships in IDEs without it too (PhpStorm, RubyMine): its adapter then does without, rather
 * than reach for classes that aren't there. Only [PythonPsiSource] touches the PSI, and only the
 * Python plugin's descriptor (vidbg-python.xml) registers it.
 */
interface PythonSource {
    /** The module's variables and its classes' attributes declared in [frame]'s file: globals and statics. */
    fun globalDeclarationsOf(project: Project, frame: XStackFrame): List<GlobalDeclaration>

    /** Where each root variable of [frame] lives, by name. */
    fun rootStorage(frame: XStackFrame): (String) -> Storage

    companion object {
        /** Null where the Python plugin isn't. */
        fun get(): PythonSource? = ApplicationManager.getApplication().getService(PythonSource::class.java)
    }
}

internal class PythonPsiSource : PythonSource {
    /**
     * The module's own variables (`global_node`, globals) and its classes' attributes
     * (`Registry.shared`, statics) declared in the frame's file. Read from the module's and the
     * class's dicts — `globals()['x']`, `vars(globals()['C'])['x']` — so a local of the same name
     * doesn't stand in, and no descriptor or `__getattr__` runs.
     */
    override fun globalDeclarationsOf(project: Project, frame: XStackFrame): List<GlobalDeclaration> {
        val position = frame.sourcePosition ?: return emptyList()
        val file = position.file
        return ReadAction.computeBlocking<List<GlobalDeclaration>, RuntimeException> {
            val module = PsiManager.getInstance(project).findFile(file) as? PyFile ?: return@computeBlocking emptyList()
            val prefix = file.path
            // At the module's own level its variables are the frame's: listed there already.
            val inFunction = PsiTreeUtil.getParentOfType(module.findElementAt(position.offset), PyFunction::class.java) != null
            val globals = if (!inFunction) emptyList() else module.topLevelAttributes.mapNotNull { it.name }.filterNot(::isDunder).distinct().map { name ->
                GlobalDeclaration("globals()[${quote(name)}]", name, "$prefix:$name", isConstant = false, storage = Storage.GLOBAL)
            }
            val statics = module.topLevelClasses.flatMap { cls ->
                val className = cls.name ?: return@flatMap emptyList()
                cls.classAttributes.mapNotNull { it.name }.filterNot(::isDunder).distinct().map { name ->
                    GlobalDeclaration(
                        "vars(globals()[${quote(className)}])[${quote(name)}]", "$className.$name", "$prefix:$className.$name",
                        isConstant = false, storage = Storage.STATIC,
                    )
                }
            }
            globals + statics
        }
    }

    /**
     * At a module's top level every variable is a global; in a function, what its `global x`
     * statements name is (not a nested function's). Dunders (`__name__`, `__file__`) are the
     * interpreter's, there in every module: not tinted.
     */
    override fun rootStorage(frame: XStackFrame): (String) -> Storage {
        val position = frame.sourcePosition ?: return { Storage.LOCAL }
        val project = ProjectLocator.getInstance().guessProjectForFile(position.file) ?: return { Storage.LOCAL }
        val (module, bound) = ReadAction.computeBlocking<Pair<Boolean, Set<String>>, RuntimeException> {
            val element = PsiManager.getInstance(project).findFile(position.file)?.findElementAt(position.offset)
                ?: return@computeBlocking false to emptySet()
            val function = PsiTreeUtil.getParentOfType(element, PyFunction::class.java) ?: return@computeBlocking true to emptySet()
            false to PsiTreeUtil.findChildrenOfType(function, PyGlobalStatement::class.java)
                .filter { PsiTreeUtil.getParentOfType(it, PyFunction::class.java) == function }
                .flatMapTo(HashSet()) { statement -> statement.globals.mapNotNull { it.name } }
        }
        return { name -> if (!isDunder(name) && (module || name in bound)) Storage.GLOBAL else Storage.LOCAL }
    }

    private companion object {
        fun isDunder(name: String): Boolean = name.length > 4 && name.startsWith("__") && name.endsWith("__")

        /** A Python string literal: `repr`-style single quotes, `\` and `'` escaped. */
        fun quote(text: String): String = "'" + text.replace("\\", "\\\\").replace("'", "\\'") + "'"
    }
}
