package us.tractat.kuilt.identity

/** Stub: the suite's red run. */
public class InMemoryPersonaKeyStore private constructor(private val medium: Medium) : PersonaKeyStore {
    public constructor() : this(Medium())

    override suspend fun newPersonaKey(): PersonaDeviceKey = TODO()

    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? = TODO()

    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> = TODO()

    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle): Unit = TODO()

    internal class Medium {
        fun snapshot(): Any = TODO()

        fun restore(records: Any): Unit = TODO()

        fun failNextWrite(): Unit = TODO()
    }

    internal companion object {
        fun over(medium: Medium): InMemoryPersonaKeyStore = InMemoryPersonaKeyStore(medium)
    }
}
