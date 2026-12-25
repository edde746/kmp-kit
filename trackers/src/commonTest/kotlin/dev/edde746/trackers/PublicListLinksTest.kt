package dev.edde746.trackers

import dev.edde746.trackers.mdblist.MdblistPublicList
import dev.edde746.trackers.trakt.TraktLists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The public lists a link or an id names, as people copy them from Trakt's and MDBList's sites. */
class PublicListLinksTest {
    @Test
    fun aListsLinkOrIdNamesIt() {
        assertEquals("/lists/123", TraktLists.listPath(" 123 "))
        assertEquals("/users/someone/lists/best-picture", TraktLists.listPath("https://trakt.tv/users/someone/lists/best-picture?sort=rank"))
        assertEquals("/lists/4325279", TraktLists.listPath("https://trakt.tv/lists/4325279"))
        assertEquals("/lists/777", TraktLists.listPath("https://app.trakt.tv/lists?id=777"))
        // A slug without its user names whichever list had it first.
        for (input in listOf("my-list", "https://trakt.tv/lists/my-list", "https://trakt.tv/users/../lists/x", "123/x", "https://example.com/a b", "")) {
            assertNull(TraktLists.listPath(input), input)
        }
        val mdblist = listOf(
            "https://mdblist.com/lists/user/slug/" to ("user/slug" to "/lists/user/slug"),
            "4242" to ("4242" to "/lists/4242"),
            "https://mdblist.com/lists/official/movies/trending" to ("official/movies/trending" to "/lists/official/trending"),
            "https://mdblist.com/lists/user/external/123?sort=rank" to ("user/external/123" to "/external/lists/123"),
        )
        for ((link, list) in mdblist) {
            assertEquals(list, MdblistPublicList.named(link)?.let { it.id to it.path }, link)
            assertEquals(list, MdblistPublicList.named(list.first)?.let { it.id to it.path }, "its id names it too")
        }
        for (input in listOf("https://mdblist.com/lists/user/../x", "https://mdblist.com/lists/user/external/x", "official/people/x", "slug", "")) {
            assertNull(MdblistPublicList.named(input), input)
        }
    }
}
