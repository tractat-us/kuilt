package us.tractat.kuilt.identity

import java.io.File

/** Stub: the red half of the TDD pair. */
internal class AndroidKeystorePersonaKeys(
    private val storeAlias: String,
    private val directory: File,
    private val backend: KeystoreBackend,
    private val selfTestVerifier: SelfTestVerifier,
    private val beforeRename: () -> Unit,
    private val beforeDirectoryForce: () -> Unit,
) : PersonaKeyStore {
    override suspend fun newPersonaKey(): PersonaDeviceKey = error("not yet")

    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? = error("not yet")

    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> = error("not yet")

    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle): Unit = error("not yet")

    internal companion object {
        const val PREFIX: String = "persona-"

        fun signingAlias(storeAlias: String, handle: PersonaKeyHandle): String = "$storeAlias-persona-${handle.value}-signing"

        fun sealingAlias(storeAlias: String, handle: PersonaKeyHandle): String = "$storeAlias-persona-${handle.value}-sealing"

        fun headFile(directory: File, handle: PersonaKeyHandle): File = File(directory, "$PREFIX${handle.value}.head")
    }
}
