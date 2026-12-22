package dev.edde746.trackers

import dev.edde746.trackers.mdblist.mdblistPublicListId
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
        assertEquals("user/slug", mdblistPublicListId("https://mdblist.com/lists/user/slug/"))
        assertEquals("4242", mdblistPublicListId("4242"))
        assertNull(mdblistPublicListId("https://mdblist.com/lists/user/../x"))
    }
}
