package com.edde746.trackers

import com.edde746.trackers.mdblist.mdblistPublicListId
import com.edde746.trackers.trakt.TraktLists
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The public lists a link or an id names, as people copy them from Trakt's and MDBList's sites. */
class PublicListLinksTest {
    @Test
    fun aListsLinkOrIdNamesIt() {
        assertEquals("123", TraktLists.listPath(" 123 "))
        assertEquals("best-picture", TraktLists.listPath("https://trakt.tv/users/someone/lists/best-picture?sort=rank"))
        assertEquals("4325279", TraktLists.listPath("https://trakt.tv/lists/4325279"))
        assertEquals("777", TraktLists.listPath("https://app.trakt.tv/lists?id=777"))
        assertEquals("my-list", TraktLists.listPath("my-list"))
        assertNull(TraktLists.listPath("https://example.com/a b"))
        assertEquals("user/slug", mdblistPublicListId("https://mdblist.com/lists/user/slug/"))
        assertEquals("4242", mdblistPublicListId("4242"))
        assertNull(mdblistPublicListId("https://mdblist.com/lists/user/../x"))
    }
}
