package me.rukh.ytm

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import me.rukh.ytm.YtMusicConstants.COMPATIBILITY_YOUTUBE_MUSIC
import org.w3c.dom.Element

private const val EXECUTOR_TYPE = "Ljava/util/concurrent/Executor;"
private const val EXTENSION_REGISTRY_TYPE = "Lcom/google/protobuf/ExtensionRegistryLite;"

private const val BRIDGE_CLASS = "Lme/rukh/ytm/cardj/CarDjBridge;"
private const val QUEUE_ACCESS_INTERFACE = "Lme/rukh/ytm/cardj/CarDjBridge\$QueueAccess;"
private const val RECEIVER_CLASS_NAME = "me.rukh.ytm.cardj.CarDjQueueReceiver"
private const val RUKHOS_PACKAGE = "me.rukh.corollalink"

/**
 * Matches YouTube Music's MusicPlaybackQueueOperationsManager.enqueue(Command) method
 * via its stable logging strings.
 */
internal object YtmQueueEnqueueFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf("L"),
    strings = listOf(
        "com/google/android/apps/youtube/music/player/queue/MusicPlaybackQueueOperationsManager",
        "enqueue",
        "enqueue item, QueueTarget: %s, position: %s",
    ),
)

/**
 * Resource half: declares [CarDjQueueReceiver] in AndroidManifest.xml and adds a <queries>
 * entry for RukhOS (`me.rukh.corollalink`) so callback broadcasts succeed on Android 11+.
 */
internal val carDjManifestPatch = resourcePatch {
    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        document("AndroidManifest.xml").use { dom ->
            val application = dom.getElementsByTagName("application").item(0) as? Element
                ?: throw PatchException("carDjManifestPatch: missing <application> in AndroidManifest.xml")

            // Avoid duplicating receiver if re-patched.
            var receiverExists = false
            val receivers = dom.getElementsByTagName("receiver")
            for (i in 0 until receivers.length) {
                val el = receivers.item(i) as? Element ?: continue
                if (el.getAttribute("android:name") == RECEIVER_CLASS_NAME) {
                    receiverExists = true
                    break
                }
            }

            if (!receiverExists) {
                val receiver = dom.createElement("receiver").apply {
                    setAttribute("android:name", RECEIVER_CLASS_NAME)
                    setAttribute("android:exported", "true")
                }
                val intentFilter = dom.createElement("intent-filter")
                for (actionName in listOf("me.rukh.ytm.ACTION_QUEUE_ADD", "me.rukh.ytm.ACTION_PING")) {
                    val action = dom.createElement("action").apply {
                        setAttribute("android:name", actionName)
                    }
                    intentFilter.appendChild(action)
                }
                receiver.appendChild(intentFilter)
                application.appendChild(receiver)
            }

            val manifestRoot = dom.documentElement
            val queriesEl = (dom.getElementsByTagName("queries").item(0) as? Element)
                ?: dom.createElement("queries").also { manifestRoot.appendChild(it) }

            var queryExists = false
            val pkgNodes = queriesEl.getElementsByTagName("package")
            for (i in 0 until pkgNodes.length) {
                val el = pkgNodes.item(i) as? Element ?: continue
                if (el.getAttribute("android:name") == RUKHOS_PACKAGE) {
                    queryExists = true
                    break
                }
            }
            if (!queryExists) {
                val pkg = dom.createElement("package").apply {
                    setAttribute("android:name", RUKHOS_PACKAGE)
                }
                queriesEl.appendChild(pkg)
            }
        }
        println("carDjManifestPatch: registered $RECEIVER_CLASS_NAME and <queries> for $RUKHOS_PACKAGE")
    }
}

/**
 * RukhOS Car DJ Queue Bridge for YouTube Music.
 *
 * Exposes a caller-authenticated local broadcast receiver (`me.rukh.ytm.ACTION_QUEUE_ADD`)
 * that injects YouTube video IDs directly into YouTube Music's live playback queue via
 * `MusicPlaybackQueueOperationsManager.enqueue(Command)` without replacing the active song.
 *
 * Coexists cleanly with official Morphe patches (including Jam queue sharing and GmsCore support).
 */
@Suppress("unused")
val carDjQueuePatch = bytecodePatch(
    name = "RukhOS Car DJ queue bridge",
    description = "Allows RukhOS to append YouTube Music tracks directly to the live playback queue via local IPC.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)
    dependsOn(carDjManifestPatch)
    extendWith("extensions/ytm-cardj.mpe")

    val allowedPackage by stringOption(
        key = "allowedPackage",
        default = RUKHOS_PACKAGE,
        title = "Allowed companion package",
        description = "Package name authorized via Android 14+ sender identity verification.",
    )

    val bridgeToken by stringOption(
        key = "bridgeToken",
        default = "",
        title = "Optional bridge token",
        description = "Optional shared secret accepted in the Intent 'token' extra (useful for ADB testing or older Android).",
    )

    execute {
        val pkgOverride = (allowedPackage ?: RUKHOS_PACKAGE).trim().ifEmpty { RUKHOS_PACKAGE }
        val tokenOverride = (bridgeToken ?: "").trim()

        val receiverClass = mutableClassDefBy("Lme/rukh/ytm/cardj/CarDjQueueReceiver;")
        if (pkgOverride != RUKHOS_PACKAGE) {
            receiverClass.methods.firstOrNull { it.name == "allowedPackage" }?.addInstructions(
                0,
                """
                    const-string v0, "${escapeSmaliString(pkgOverride)}"
                    return-object v0
                """.trimIndent(),
            )
        }
        if (tokenOverride.isNotEmpty()) {
            receiverClass.methods.firstOrNull { it.name == "bridgeToken" }?.addInstructions(
                0,
                """
                    const-string v0, "${escapeSmaliString(tokenOverride)}"
                    return-object v0
                """.trimIndent(),
            )
        }
        val enqueueMethod = YtmQueueEnqueueFingerprint.originalMethod
        val managerType = enqueueMethod.definingClass
        val managerClass = mutableClassDefBy(managerType)
        val commandType = enqueueMethod.parameterTypes.single().toString()

        // 1. Resolve MusicPlaybackQueueOperationsManager's Executor field.
        val executorField = managerClass.fields.singleOrNull { it.type == EXECUTOR_TYPE }
            ?: throw PatchException(
                "carDjQueuePatch: expected single $EXECUTOR_TYPE field on $managerType, found " +
                    managerClass.fields.filter { it.type == EXECUTOR_TYPE }.map { it.name },
            )

        // 2. Resolve Command's static DEFAULT_INSTANCE field and ensure it is public.
        val commandClass = mutableClassDefBy(commandType)
        val commandDefaultInstance = commandClass.fields.firstOrNull {
            AccessFlags.STATIC.isSet(it.accessFlags) && it.type == commandType
        } ?: throw PatchException("carDjQueuePatch: missing static default instance on $commandType")
        makePublic(commandDefaultInstance)

        // 3. Walk Command's superclass chain to find GeneratedMessageLite.parseFrom(T, byte[], ExtensionRegistryLite).
        val (parserDefiningClass, parserMethodName, parserBaseType) = resolveProtoParser(commandType)

        // Ensure parseFrom is public so managerClass can invoke it across packages.
        val parserOwner = mutableClassDefBy(parserDefiningClass)
        val parserMutable = parserOwner.methods.first {
            it.name == parserMethodName &&
                AccessFlags.STATIC.isSet(it.accessFlags) &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0].toString() == parserBaseType &&
                it.parameterTypes[1].toString() == "[B" &&
                it.parameterTypes[2].toString() == EXTENSION_REGISTRY_TYPE
        }
        makePublic(parserMutable)

        // 4. Make MusicPlaybackQueueOperationsManager implement CarDjBridge$QueueAccess.
        if (QUEUE_ACCESS_INTERFACE !in managerClass.interfaces) {
            managerClass.interfaces.add(QUEUE_ACCESS_INTERFACE)
        }

        // 5. Add patch_carDjExecutor()Ljava/util/concurrent/Executor;
        val executorGetter = MutableMethod(
            ImmutableMethod(
                managerType,
                "patch_carDjExecutor",
                emptyList(),
                EXECUTOR_TYPE,
                AccessFlags.PUBLIC.value,
                emptySet(),
                emptySet(),
                ImmutableMethodImplementation(2, emptyList(), emptyList(), emptyList()),
            ),
        )
        executorGetter.addInstructions(
            0,
            """
                iget-object v0, p0, $managerType->${executorField.name}:$EXECUTOR_TYPE
                return-object v0
            """.trimIndent(),
        )
        managerClass.methods.add(executorGetter)

        // 6. Add patch_carDjEnqueue([B)V calling native enqueue(Command)
        val enqueueInvoke = if (AccessFlags.PRIVATE.isSet(enqueueMethod.accessFlags)) {
            "invoke-direct"
        } else {
            "invoke-virtual"
        }
        val enqueueHelper = MutableMethod(
            ImmutableMethod(
                managerType,
                "patch_carDjEnqueue",
                listOf(ImmutableMethodParameter("[B", emptySet(), "commandBytes")),
                "V",
                AccessFlags.PUBLIC.value,
                emptySet(),
                emptySet(),
                ImmutableMethodImplementation(5, emptyList(), emptyList(), emptyList()),
            ),
        )
        enqueueHelper.addInstructions(
            0,
            """
                sget-object v0, $commandType->${commandDefaultInstance.name}:$commandType
                invoke-static {}, $EXTENSION_REGISTRY_TYPE->getGeneratedRegistry()$EXTENSION_REGISTRY_TYPE
                move-result-object v1
                invoke-static {v0, p1, v1}, $parserDefiningClass->$parserMethodName($parserBaseType[B$EXTENSION_REGISTRY_TYPE)$parserBaseType
                move-result-object v0
                check-cast v0, $commandType
                $enqueueInvoke {p0, v0}, $managerType->${enqueueMethod.name}($commandType)V
                return-void
            """.trimIndent(),
        )
        managerClass.methods.add(enqueueHelper)

        // 7. Capture every constructed MusicPlaybackQueueOperationsManager instance before RETURN_VOID.
        val constructors = managerClass.methods.filter { it.name == "<init>" }
        if (constructors.isEmpty()) {
            throw PatchException("carDjQueuePatch: no constructors found on $managerType")
        }
        var hookSites = 0
        for (ctor in constructors) {
            val impl = ctor.implementation ?: continue
            val returnIndices = impl.instructions
                .withIndex()
                .filter { it.value.opcode == Opcode.RETURN_VOID }
                .map { it.index }
                .asReversed()
            for (idx in returnIndices) {
                ctor.addInstructions(
                    idx,
                    "invoke-static/range {p0 .. p0}, $BRIDGE_CLASS->capture($QUEUE_ACCESS_INTERFACE)V",
                )
                hookSites++
            }
        }
        if (hookSites == 0) {
            throw PatchException("carDjQueuePatch: no RETURN_VOID found in $managerType.<init>")
        }

        println(
            "carDjQueuePatch: wired $managerType (cmd=$commandType, parser=$parserDefiningClass->$parserMethodName, " +
                "executor=${executorField.name}, ctorHooks=$hookSites)",
        )
    }
}

private data class ProtoParserRef(
    val definingClass: String,
    val methodName: String,
    val baseType: String,
)

private fun app.morphe.patcher.patch.BytecodePatchContext.resolveProtoParser(
    commandType: String,
): ProtoParserRef {
    var current: ClassDef? = classDefBy(commandType)
    while (current != null) {
        val superType = current.superclass ?: break
        val superDef = classDefByOrNull(superType) ?: break
        val match = superDef.methods.firstOrNull { m ->
            AccessFlags.STATIC.isSet(m.accessFlags) &&
                m.parameterTypes.size == 3 &&
                m.parameterTypes[0].toString() == superType &&
                m.parameterTypes[1].toString() == "[B" &&
                m.parameterTypes[2].toString() == EXTENSION_REGISTRY_TYPE &&
                m.returnType == superType
        }
        if (match != null) {
            return ProtoParserRef(superDef.type, match.name, superType)
        }
        current = superDef
    }
    throw PatchException(
        "carDjQueuePatch: could not resolve parseFrom(T, byte[], ExtensionRegistryLite) in superclass chain of $commandType",
    )
}

private fun makePublic(field: app.morphe.patcher.util.proxy.mutableTypes.MutableField) {
    val cleaned = field.accessFlags and
        AccessFlags.PRIVATE.value.inv() and
        AccessFlags.PROTECTED.value.inv()
    field.accessFlags = cleaned or AccessFlags.PUBLIC.value
}

private fun makePublic(method: MutableMethod) {
    val cleaned = method.accessFlags and
        AccessFlags.PRIVATE.value.inv() and
        AccessFlags.PROTECTED.value.inv()
    method.accessFlags = cleaned or AccessFlags.PUBLIC.value
}

private fun escapeSmaliString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "")
