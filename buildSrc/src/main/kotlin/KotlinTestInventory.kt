import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.lang.ASTNode
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.lexer.KotlinLexer
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

data class TestId(val module: String, val className: String, val signature: String)

data class TestDeclaration(
    val id: TestId,
    val path: String,
    val line: Int,
    val structure: List<String>,
    val disabled: Boolean
)

@OptIn(CoreEnvironmentDeprecation::class, CompilerConfiguration.Internals::class, ExperimentalCompilerApi::class)
class KotlinTestInventory : AutoCloseable {
    private val disposable = Disposer.newDisposable()
    private val environment = KotlinCoreEnvironment.createForProduction(
        disposable,
        CompilerConfiguration().apply { extensionsStorage = CompilerPluginRegistrar.ExtensionStorage() },
        EnvironmentConfigFiles.JVM_CONFIG_FILES
    )
    private val factory = KtPsiFactory(environment.project, false)

    fun read(module: String, path: String, source: String): List<TestDeclaration> {
        val file = factory.createFile(path.substringAfterLast('/'), source)
        val error = PsiTreeUtil.findChildOfType(file, PsiErrorElement::class.java)
        require(error == null) { "Cannot parse $path: ${error?.errorDescription}" }

        val annotations = AnnotationNames(file)
        return buildList {
            fun visit(declarations: List<KtDeclaration>, parents: List<KtClassOrObject>) {
                for (declaration in declarations) when (declaration) {
                    is KtClassOrObject -> visit(declaration.declarations, parents + declaration)
                    is KtNamedFunction -> {
                        if (!annotations.isTest(declaration)) continue
                        add(describe(module, path, source, file, declaration, parents, annotations))
                    }
                }
            }
            visit(file.declarations, emptyList())
        }
    }

    override fun close() {
        Disposer.dispose(disposable)
    }
}

private fun describe(
    module: String,
    path: String,
    source: String,
    file: KtFile,
    function: KtNamedFunction,
    parents: List<KtClassOrObject>,
    annotations: AnnotationNames
): TestDeclaration {
    val className = (listOf(file.packageFqName.asString()) + parents.mapNotNull { it.name })
        .filter { it.isNotEmpty() }
        .joinToString(".")
    val parameters = function.valueParameters.joinToString(",") {
        kotlinTokens(it.typeReference?.text.orEmpty()).joinToString(" ")
    }
    val signature = "${function.name}($parameters)"
    val parentAnnotations = parents.flatMap { it.annotationEntries }.flatMap { kotlinStructure(it) }
    return TestDeclaration(
        id = TestId(module, className, signature),
        path = path,
        line = source.take(function.textOffset).count { it == '\n' } + 1,
        structure = parentAnnotations + kotlinStructure(function),
        disabled = annotations.isDisabled(function) || parents.any { annotations.isDisabled(it) }
    )
}

private class AnnotationNames(file: KtFile) {
    private val imports = file.importDirectives.filter { !it.isAllUnder }.associate {
        (it.aliasName ?: it.importedFqName?.shortName()?.asString()) to it.importedFqName?.asString()
    }
    private val wildcardImports = file.importDirectives.filter { it.isAllUnder }
        .mapNotNull { it.importedFqName?.asString() }

    fun isTest(declaration: KtModifierListOwner): Boolean = hasAnnotation(declaration, testAnnotations)

    fun isDisabled(declaration: KtModifierListOwner): Boolean = hasAnnotation(declaration, disabledAnnotations)

    private fun hasAnnotation(declaration: KtModifierListOwner, names: Set<String>): Boolean =
        declaration.annotationEntries.any { entry ->
            val name = kotlinTokens(entry.typeReference?.text.orEmpty()).joinToString("")
            when {
                '.' in name -> name in names
                name in imports -> imports[name] in names
                else -> wildcardImports.any { "$it.$name" in names }
            }
        }
}

private val testAnnotations = setOf(
    "kotlin.test.Test",
    "org.junit.jupiter.api.Test",
    "org.junit.jupiter.api.TestFactory",
    "org.junit.jupiter.api.RepeatedTest",
    "org.junit.jupiter.api.TestTemplate",
    "org.junit.jupiter.params.ParameterizedTest"
)

private val disabledAnnotations = setOf("org.junit.jupiter.api.Disabled", "kotlin.test.Ignore")

private fun kotlinStructure(element: KtElement): List<String> = buildList {
    // Keep tree shape: a newline after `return` can change behaviour without changing lexical tokens.
    fun visit(node: ASTNode) {
        val type = node.elementType
        if (type == KtTokens.WHITE_SPACE || KtTokens.COMMENTS.contains(type)) return
        add(type.toString())
        var child = node.firstChildNode
        if (child == null) add(node.text)
        while (child != null) {
            visit(child)
            child = child.treeNext
        }
        add("END")
    }
    visit(element.node)
}

private fun kotlinTokens(source: String): List<String> = buildList {
    val lexer = KotlinLexer()
    lexer.start(source)
    while (lexer.tokenType != null) {
        val type = lexer.tokenType
        if (type != KtTokens.WHITE_SPACE && !KtTokens.COMMENTS.contains(type)) {
            add(source.substring(lexer.tokenStart, lexer.tokenEnd))
        }
        lexer.advance()
    }
}
