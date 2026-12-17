/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPostfixExpression
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UFile
import org.jetbrains.uast.toUElementOfType

/**
 * Guards invariants in `li.mercury.bigbrother.hook` production code, which runs
 * inside `system_server` and system content providers:
 * - No non-null assertions (`!!`); fail open instead.
 * - Background threads must go through `HookThreads` so every thread has an
 *   uncaught-exception handler.
 * - Every `hook(...).intercept(...)` chain must explicitly declare its
 *   `setExceptionMode(...)`.
 */
class HookSafetyDetector :
    Detector(),
    SourceCodeScanner {
    override fun getApplicableUastTypes() = listOf(UFile::class.java)

    override fun createUastHandler(context: JavaContext): UElementHandler? {
        if (context.isTestSource || context.isGeneratedSource) return null

        return object : UElementHandler() {
            override fun visitFile(node: UFile) {
                val file = node.sourcePsi as? KtFile ?: return
                val pkg = file.packageFqName.asString()
                if (pkg != HOOK_PACKAGE && !pkg.startsWith("$HOOK_PACKAGE.")) return

                checkNotNullAssertions(context, file)
                checkCalls(context, file)
            }
        }
    }

    private fun checkNotNullAssertions(context: JavaContext, file: KtFile) {
        for (postfix in PsiTreeUtil.findChildrenOfType(file, KtPostfixExpression::class.java)) {
            if (postfix.operationToken == KtTokens.EXCLEXCL) {
                context.report(
                    ISSUE,
                    postfix,
                    context.getLocation(postfix),
                    "Avoid non-null assertion (!!) in hook code; fail open instead.",
                )
            }
        }
    }

    private fun checkCalls(context: JavaContext, file: KtFile) {
        val allowRawThreads = file.name == HOOK_THREADS_FILE
        val threadImports = importedKotlinThreadNames(file)
        for (call in PsiTreeUtil.findChildrenOfType(file, KtCallExpression::class.java)) {
            val callee = call.calleeExpression?.text ?: continue
            if (!allowRawThreads && isRawThreadCreation(call, callee, threadImports)) {
                context.report(
                    ISSUE,
                    call,
                    context.getLocation(call),
                    "Use HookThreads to create background threads in hook code so uncaught exceptions cannot terminate system_server.",
                )
            }
            if (callee == "intercept" && missesExceptionMode(call)) {
                context.report(
                    ISSUE,
                    call,
                    context.getLocation(call),
                    "Explicitly call setExceptionMode(...) before intercept(...) in hook code.",
                )
            }
        }
    }

    private fun importedKotlinThreadNames(file: KtFile): Set<String> {
        val names = HashSet<String>()
        for (directive in file.importDirectives) {
            val fqName = directive.importedFqName?.asString() ?: continue
            if (directive.isAllUnder) {
                if (fqName == "kotlin.concurrent") names += "thread"
                continue
            }
            if (fqName == "kotlin.concurrent.thread") {
                names += directive.aliasName ?: "thread"
            }
        }
        return names
    }

    private fun isRawThreadCreation(call: KtCallExpression, callee: String, threadImports: Set<String>): Boolean {
        val resolved = call.toUElementOfType<UCallExpression>()?.resolve()
        if (resolved != null) {
            val owner = resolved.containingClass?.qualifiedName ?: return false
            return when {
                resolved.isConstructor -> owner == "java.lang.Thread" || owner == "android.os.HandlerThread"
                resolved.name == "thread" -> owner.startsWith("kotlin.concurrent.")
                resolved.name in RAW_EXECUTORS -> owner == "java.util.concurrent.Executors"
                else -> false
            }
        }
        val dot = call.parent as? KtDotQualifiedExpression
        val receiver = if (dot != null && dot.selectorExpression === call) dot.receiverExpression.text else null
        return when {
            callee == "Thread" -> receiver == null || receiver == "java.lang"
            callee == "HandlerThread" -> receiver == null || receiver == "android.os"
            callee == "thread" -> receiver == "kotlin.concurrent" || (receiver == null && callee in threadImports)
            callee in threadImports -> receiver == null
            callee in RAW_EXECUTORS -> receiver != null && receiver.endsWith("Executors")
            else -> false
        }
    }

    private fun missesExceptionMode(interceptCall: KtCallExpression): Boolean {
        val dot = interceptCall.parent as? KtDotQualifiedExpression ?: return false
        if (dot.selectorExpression !== interceptCall) return false
        var hasHook = false
        var hasMode = false
        var current: KtExpression? = dot.receiverExpression
        while (current != null) {
            when (current) {
                is KtDotQualifiedExpression -> {
                    val name = (current.selectorExpression as? KtCallExpression)?.calleeExpression?.text
                    if (name == "hook" || name == "hookClassInitializer") hasHook = true
                    if (name == "setExceptionMode") hasMode = true
                    current = current.receiverExpression
                }

                is KtCallExpression -> {
                    val name = current.calleeExpression?.text
                    if (name == "hook" || name == "hookClassInitializer") hasHook = true
                    if (name == "setExceptionMode") hasMode = true
                    current = null
                }

                else -> current = null
            }
        }
        return hasHook && !hasMode
    }

    companion object {
        private const val HOOK_PACKAGE = "li.mercury.bigbrother.hook"
        private const val HOOK_THREADS_FILE = "HookThreads.kt"
        private val RAW_EXECUTORS = setOf(
            "newSingleThreadExecutor",
            "newSingleThreadScheduledExecutor",
            "newFixedThreadPool",
            "newCachedThreadPool",
            "newScheduledThreadPool",
        )

        val ISSUE = Issue.create(
            id = "HookSafety",
            briefDescription = "Unsafe construct in system_server or provider hook code",
            explanation = "Hook code runs in system_server or system providers. Avoid non-null assertions, create threads through HookThreads, and specify setExceptionMode on every hook.",
            category = Category.CORRECTNESS,
            priority = 8,
            severity = Severity.ERROR,
            implementation = Implementation(HookSafetyDetector::class.java, Scope.JAVA_FILE_SCOPE),
        )
    }
}
