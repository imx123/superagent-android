package superagent.android.nativecapability

import org.junit.Assert.*
import org.junit.Test

class NoticeContentTest {
    @Test fun legacyGrantDoesNotAuthorizeAnyText() {
        assertEquals(NoticeMode.Metadata, NoticeGrant.parse("42:legacy")?.mode)
        assertEquals("42:id:full",NoticeGrant.parse("42:id:full")?.encode())
        assertNull(NoticeGrant.parse("42:id:unknown"))
        assertNull(NoticeGrant.parse("42:id:off"))
        assertEquals(NoticeMode.Title,NoticeMode.Title.intersect(NoticeMode.Full))
        assertEquals(NoticeMode.Off,NoticeMode.Full.intersect(NoticeMode.Off))
    }

    @Test fun rejectsPublicSecretsAndBareCodesEvenWhenObfuscated() {
        listOf("Your OTP is 123456", "驗證碼：１２３４５６", "123-456", "O\u200bTP", "Verification code", "你的密钥")
            .forEach { title -> assertNull(NoticeContent.clean(NoticeMode.Title,title,null)) }
        assertNull(NoticeContent.clean(NoticeMode.Full,"Sign in","One-time code: 454993"))
        assertNull(NoticeContent.clean(NoticeMode.Full,null,"\u0000 \u200b"))
    }

    @Test fun usesPlainBoundedUnicodeFieldsAndNeverBodyInTitleMode() {
        val emoji = "🚀"
        val full = NoticeContent.clean(NoticeMode.Full,"A\r\n　B" + emoji.repeat(170),emoji.repeat(900))!!
        assertEquals(160,full.title.codePointCount(0,full.title.length))
        assertEquals(800,full.body.codePointCount(0,full.body.length))
        assertTrue(full.title.startsWith("A B"))
        assertTrue(full.title.endsWith(emoji))
        assertTrue(full.body.endsWith(emoji))
        assertEquals("", NoticeContent.clean(NoticeMode.Title,"Weather","Fresh snow")?.body)
        assertNull(NoticeContent.clean(NoticeMode.Metadata,"Weather","Fresh snow"))
    }

    @Test fun upgradedWireIsPopulatedAndSignedInOrderWithoutChangingEventIdentity() {
        val e = ExternalNotice.create("example.publisher","example.local","synthetic",1,false)!!
        val c = NoticeContent.clean(NoticeMode.Title,"預報","Never this")!!
        val body = e.wireBody("i","k","s",c)
        assertEquals(setOf("installationId","keyId","eventId","packageName","postedAt","signature","contentMode","title","body"),body.keys)
        assertEquals(e.wireBody("i","k","s")["eventId"],body["eventId"])
        assertEquals("\"\"",body["body"].toString())
        assertTrue(e.signingInput("n","i","k",c).startsWith("43:superagent.android.external-notification.v2"))
        assertTrue(e.signingInput("n","i","k",c).endsWith("5:title6:預報0:"))
    }

    @Test fun anObservedDowngradeAbandonsPendingSend() {
        val p = LatestNoticePolicy()
        assertEquals(NoticeMode.Metadata,p.limit(NoticeMode.Metadata))
        assertEquals(NoticeMode.Metadata,p.limit(NoticeMode.Full))
        assertNull(p.limit(NoticeMode.Title))
        assertNull(p.limit(NoticeMode.Full))
    }
}
