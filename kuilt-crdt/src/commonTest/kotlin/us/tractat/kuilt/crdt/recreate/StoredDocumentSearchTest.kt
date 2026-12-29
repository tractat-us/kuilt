package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.Document
import kotlin.test.Test

/**
 * The real [Document] against the plain [Rule], with values and objects (#3126): every short history,
 * and long ones drawn at random. [RecreatedKeySearchTest] has the controls that show the search finds faults.
 */
class StoredDocumentSearchTest {
    private val drop = Action.Remove(at("p"))

    private val alphabets: Map<String, List<Action>> = mapOf(
        "fields" to Alphabets.fields,
        "a value and an object at one key" to listOf(
            Action.Write(at("p")), Action.Write(at("p"), Shape.EMPTY), Action.Write(at("p"), Shape.OBJECT),
            Action.Write(at("p", "q")), Action.Remove(at("p", "q")), drop,
        ),
        "an object in an object" to listOf(
            Action.Write(at("p", "q")), Action.Write(at("p", "q", "v")), Action.Write(at("p", "q", "w")),
            Action.Remove(at("p", "q", "v")), Action.Remove(at("p", "q")), drop,
        ),
    )

    @Test
    fun everyShortHistoryKeepsThePlainRule() {
        for ((name, alphabet) in alphabets) clean(name, HistorySearch(StoredDocument, alphabet, people = 2, length = 4, gaps = false).run())
    }

    /** A change may arrive before one that its author built on. */
    @Test
    fun everyShortHistoryWithGapsKeepsThePlainRule() {
        for ((name, alphabet) in alphabets) clean(name, HistorySearch(StoredDocument, alphabet, people = 3, length = 3, gaps = true).run())
    }

    /** The draws are of lists too, and those are passed over. So these are longer than the prototype's. */
    @Test
    fun longRandomHistoriesKeepThePlainRule() {
        for (gaps in listOf(false, true)) clean("gaps=$gaps", RandomHistories(StoredDocument, people = 3, actions = 30, gaps).run(1..400))
    }
}
