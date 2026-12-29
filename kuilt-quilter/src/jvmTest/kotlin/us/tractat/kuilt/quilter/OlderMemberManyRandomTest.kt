package us.tractat.kuilt.quilter

import kotlin.test.Test

/**
 * More sessions than [OlderMemberRandomTest] has, on the one target where they are quick. They are in
 * parts, because a slow runner does not get through all of them within one test's time limit.
 */
class OlderMemberManyRandomTest : OlderMemberSessions() {
    @Test fun holdsInSessions101To130() = holdsInSessions((101..130).toList())

    @Test fun holdsInSessions131To160() = holdsInSessions((131..160).toList())

    @Test fun holdsInSessions161To190() = holdsInSessions((161..190).toList())

    @Test fun holdsInSessions191To220() = holdsInSessions((191..220).toList())

    @Test fun holdsInSessions221To250() = holdsInSessions((221..250).toList())
}
