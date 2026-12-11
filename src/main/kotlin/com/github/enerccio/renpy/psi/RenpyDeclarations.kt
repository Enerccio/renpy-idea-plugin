package com.github.enerccio.renpy.psi

import com.github.enerccio.renpy.index.RenpyIndexKeys
import com.github.enerccio.renpy.lang.RenpyLanguage
import com.github.enerccio.renpy.lang.RenpyTokenTypes
import com.intellij.icons.AllIcons
import com.intellij.lang.ASTNode
import com.intellij.navigation.ItemPresentation
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.StubBasedPsiElement
import com.intellij.psi.stubs.IStubElementType
import com.intellij.psi.stubs.IndexSink
import com.intellij.psi.stubs.StubBase
import com.intellij.psi.stubs.StubElement
import com.intellij.psi.stubs.StubInputStream
import com.intellij.psi.stubs.StubOutputStream
import com.intellij.extapi.psi.StubBasedPsiElementBase
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.util.IncorrectOperationException
import javax.swing.Icon

/** The kinds of names a Ren'Py game declares. */
enum class RenpyDeclKind(val title: String) {
    LABEL("label"),
    SCREEN("screen"),
    IMAGE("image"),
    DEFINE("define"),
    DEFAULT("default"),
    TRANSFORM("transform"),
    STYLE("style"),

    /** `name = ...`, `def name`, `class name` at the top level of a python block. */
    PYTHON("python"),
}

class RenpyDeclarationStub(
    parent: StubElement<*>?,
    type: IStubElementType<*, *>,
    /** As written: `.local`, `eileen happy`, `audio.theme`. */
    val name: String,
    /** The index key: full label name (`start.local`), image tag, full store name. */
    val key: String,
    val flags: Int,
) : StubBase<RenpyDeclaration>(parent, type) {
    val isCharacter: Boolean get() = flags and FLAG_CHARACTER != 0

    companion object {
        const val FLAG_CHARACTER = 1
    }
}

class RenpyDeclarationElementType(debugName: String, val kind: RenpyDeclKind) :
    IStubElementType<RenpyDeclarationStub, RenpyDeclaration>(debugName, RenpyLanguage) {

    // toString() is the debug name (its getter is internal).
    override fun getExternalId(): String = "renpy.$this"
    override fun createPsi(stub: RenpyDeclarationStub): RenpyDeclaration = RenpyDeclaration(stub, this)

    override fun createStub(psi: RenpyDeclaration, parentStub: StubElement<out PsiElement>?): RenpyDeclarationStub =
        RenpyDeclarationStub(parentStub, this, psi.name ?: "", psi.indexKey, psi.computeFlags())

    override fun shouldCreateStub(node: ASTNode): Boolean = node.findChildByType(RenpyElementTypes.NAME) != null

    override fun serialize(stub: RenpyDeclarationStub, dataStream: StubOutputStream) {
        dataStream.writeName(stub.name)
        dataStream.writeName(stub.key)
        dataStream.writeVarInt(stub.flags)
    }

    override fun deserialize(dataStream: StubInputStream, parentStub: StubElement<*>?): RenpyDeclarationStub =
        RenpyDeclarationStub(parentStub, this, dataStream.readNameString() ?: "", dataStream.readNameString() ?: "", dataStream.readVarInt())

    override fun indexStub(stub: RenpyDeclarationStub, sink: IndexSink) {
        if (stub.key.isEmpty()) return
        when (kind) {
            RenpyDeclKind.LABEL -> sink.occurrence(RenpyIndexKeys.LABELS, stub.key)
            RenpyDeclKind.SCREEN -> sink.occurrence(RenpyIndexKeys.SCREENS, stub.key)
            RenpyDeclKind.IMAGE -> sink.occurrence(RenpyIndexKeys.IMAGES, stub.key)
            RenpyDeclKind.TRANSFORM -> {
                sink.occurrence(RenpyIndexKeys.TRANSFORMS, stub.key)
                sink.occurrence(RenpyIndexKeys.STORE, stub.key)
            }
            RenpyDeclKind.STYLE -> sink.occurrence(RenpyIndexKeys.STYLES, stub.key)
            RenpyDeclKind.DEFINE, RenpyDeclKind.DEFAULT, RenpyDeclKind.PYTHON -> {
                sink.occurrence(RenpyIndexKeys.STORE, stub.key)
                if (stub.isCharacter) sink.occurrence(RenpyIndexKeys.CHARACTERS, stub.key)
            }
        }
    }
}

/** Stub element types; registered (eagerly) through `stubElementTypeHolder`. */
object RenpyStubTypes {
    @JvmField val LABEL = RenpyDeclarationElementType("LABEL", RenpyDeclKind.LABEL)
    @JvmField val SCREEN = RenpyDeclarationElementType("SCREEN", RenpyDeclKind.SCREEN)
    @JvmField val IMAGE = RenpyDeclarationElementType("IMAGE", RenpyDeclKind.IMAGE)
    @JvmField val DEFINE = RenpyDeclarationElementType("DEFINE", RenpyDeclKind.DEFINE)
    @JvmField val DEFAULT = RenpyDeclarationElementType("DEFAULT", RenpyDeclKind.DEFAULT)
    @JvmField val TRANSFORM = RenpyDeclarationElementType("TRANSFORM", RenpyDeclKind.TRANSFORM)
    @JvmField val STYLE = RenpyDeclarationElementType("STYLE", RenpyDeclKind.STYLE)
    @JvmField val PYTHON_DEF = RenpyDeclarationElementType("PYTHON_DEF", RenpyDeclKind.PYTHON)
}

/** A label, screen, image, define/default, transform, style or python-assigned store name. */
class RenpyDeclaration : StubBasedPsiElementBase<RenpyDeclarationStub>, StubBasedPsiElement<RenpyDeclarationStub>, PsiNameIdentifierOwner {
    constructor(node: ASTNode) : super(node)
    constructor(stub: RenpyDeclarationStub, type: IStubElementType<*, *>) : super(stub, type)

    val kind: RenpyDeclKind get() = (elementType as RenpyDeclarationElementType).kind

    override fun getNameIdentifier(): PsiElement? = node.findChildByType(RenpyElementTypes.NAME)?.psi

    /** The name as written; image names have their words joined by single spaces. */
    override fun getName(): String? {
        greenStub?.let { return it.name }
        val id = nameIdentifier ?: return null
        return RenpyPsiUtil.nameText(id)
    }

    /** The key this declaration is indexed under. */
    val indexKey: String
        get() {
            greenStub?.let { return it.key }
            val name = name ?: return ""
            return when (kind) {
                RenpyDeclKind.LABEL -> RenpyPsiUtil.fullLabelName(this, name)
                RenpyDeclKind.IMAGE -> name.substringBefore(' ')
                RenpyDeclKind.PYTHON, RenpyDeclKind.DEFINE, RenpyDeclKind.DEFAULT -> RenpyPsiUtil.storePrefix(this) + name.removePrefix("store.")
                else -> name
            }
        }

    /** Image attributes (`eileen happy` → [happy]). */
    val imageAttributes: List<String> get() = name?.split(' ')?.drop(1).orEmpty()

    val isCharacter: Boolean
        get() = greenStub?.isCharacter ?: (computeFlags() and RenpyDeclarationStub.FLAG_CHARACTER != 0)

    internal fun computeFlags(): Int {
        if (kind != RenpyDeclKind.DEFINE && kind != RenpyDeclKind.DEFAULT && kind != RenpyDeclKind.PYTHON) return 0
        // `define e = Character(...)` (or NVLCharacter / DynamicCharacter / any *Character factory).
        var node = nameIdentifier?.node?.treeNext
        var sawAssign = false
        while (node != null) {
            val t = node.elementType
            // A define/default value is wrapped in PYTHON_CODE: look inside it.
            if (sawAssign && t == RenpyElementTypes.PYTHON_CODE) {
                node = node.firstChildNode
                continue
            }
            if (t == RenpyTokenTypes.OPERATOR && node.text == "=") sawAssign = true
            else if (sawAssign && t == RenpyTokenTypes.IDENTIFIER) {
                val next = PsiTreeUtil.skipWhitespacesAndCommentsForward(node.psi)
                return if (node.text.endsWith("Character") && next?.node?.elementType == RenpyTokenTypes.LPAR) RenpyDeclarationStub.FLAG_CHARACTER else 0
            } else if (sawAssign && t != com.intellij.psi.TokenType.WHITE_SPACE) return 0
            node = node.treeNext
        }
        return 0
    }

    override fun setName(name: String): PsiElement {
        if (kind == RenpyDeclKind.IMAGE) throw IncorrectOperationException("Image names cannot be renamed")
        val id = nameIdentifier ?: throw IncorrectOperationException("No name")
        id.replace(RenpyElementFactory.createName(project, name))
        return this
    }

    override fun getTextOffset(): Int = nameIdentifier?.textOffset ?: super.getTextOffset()

    fun icon(): Icon = when (kind) {
        RenpyDeclKind.LABEL -> AllIcons.Nodes.Method
        RenpyDeclKind.SCREEN -> AllIcons.Nodes.Class
        RenpyDeclKind.IMAGE -> AllIcons.FileTypes.Image
        RenpyDeclKind.DEFINE -> if (isCharacter) AllIcons.Nodes.Template else AllIcons.Nodes.Constant
        RenpyDeclKind.DEFAULT -> AllIcons.Nodes.Variable
        RenpyDeclKind.TRANSFORM -> AllIcons.Nodes.Function
        RenpyDeclKind.STYLE -> AllIcons.Nodes.Property
        RenpyDeclKind.PYTHON -> AllIcons.Nodes.Variable
    }

    override fun getIcon(flags: Int): Icon = icon()

    override fun getPresentation(): ItemPresentation = object : ItemPresentation {
        override fun getPresentableText(): String = (if (kind == RenpyDeclKind.LABEL) indexKey else name) ?: "?"
        override fun getLocationString(): String = kind.title + " · " + containingFile.name
        override fun getIcon(unused: Boolean): Icon = icon()
    }

    override fun toString(): String = "RenpyDeclaration(${kind.name}: $name)"
}
