package superagent.android.nativecapability

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AgentResourceSafetyTest {
    @Test fun defaultReadOnlyAndUnknownDocumentCannotResolve() {
        val a="content://synthetic.documents/documents/1"
        val b="content://synthetic.documents/documents/2"
        val A=DocumentBytes.id(a); val B=DocumentBytes.id(b)
        val selected=mapOf(A to a,B to b)
        fun lookup(id:String,w:Boolean,readIds:Set<String>,writeIds:Set<String>,allowed:Boolean=true)=
            resolveScopedDocument(id,selected,readIds,writeIds,w) { _,_ -> allowed }
        assertEquals(a,lookup(A,false,setOf(A),emptySet()))
        assertNull(lookup(A,true,setOf(A),emptySet()))
        assertNull(lookup(B,false,setOf(A),setOf(B)))
        assertNull(lookup(a,true,setOf(A),setOf(A)))
        assertNull(lookup("file:///other",true,setOf(A),setOf(A)))
        assertNull(lookup(B,true,setOf(A),setOf(A)))
        assertEquals(a,lookup(A,true,setOf(A),setOf(A)))
        assertNull(lookup(A,true,setOf(A),setOf(A),false))
    }

    @Test fun scopeRevokedDuringConfirmedProposalNeverChangesAnything() {
        var enabled=true
        var writes=0
        val r=confirmScopedWrite({enabled},{ check -> assertTrue(check()); enabled=false; true }) { writes++; "done" }
        assertNull(r); assertEquals(0,writes)
        enabled=true
        assertNull(confirmScopedWrite({enabled},{ false }) { writes++ })
        assertEquals(0,writes)
        assertEquals("done",confirmScopedWrite({enabled},{ check -> check() }) { writes++; "done" })
        assertEquals(1,writes)
    }

    @Test fun sizeLimitDigestAndBinaryDoNotPretendToBeText() {
        assertArrayEquals(ByteArray(DocumentBytes.LIMIT),DocumentBytes.bounded(ByteArray(DocumentBytes.LIMIT).inputStream()))
        assertTrue(runCatching {DocumentBytes.bounded(ByteArray(DocumentBytes.LIMIT+1).inputStream())}.isFailure)
        assertNull(DocumentBytes.utf8(byteArrayOf(-1)))
        assertEquals("测试",DocumentBytes.utf8("测试".toByteArray()))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",DocumentBytes.digest(byteArrayOf()))
    }

    private fun start(queue: WriteApprovalQueue,allowed: () -> Boolean = {true}): Pair<FutureTask<Boolean>,WritePreview> {
        val future=FutureTask { queue.await("signed synthetic target",allowed) }
        Thread(future).apply { isDaemon=true; start() }
        val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3)
        while(queue.previews.value==null && System.nanoTime()<until) Thread.sleep(1)
        return future to requireNotNull(queue.previews.value)
    }
    @Test fun aWriteNeedsCurrentForegroundAndExactOneTimeDecision() {
        val q=WriteApprovalQueue(3000); val owner=Any()
        assertFalse(q.await("unowned"){true})
        q.resume(owner)
        val (f,p)=start(q)
        q.answer(Any(),p.id,true); q.answer(owner,"invented",true)
        assertFalse(f.isDone)
        assertFalse(q.await("second concurrent write"){true})
        q.answer(owner,p.id,true)
        assertTrue(f.get(2,TimeUnit.SECONDS))
        val (second,next)=start(q)
        q.answer(owner,p.id,true)
        assertFalse(second.isDone)
        q.answer(owner,next.id,false)
        assertFalse(second.get(2,TimeUnit.SECONDS)); assertNull(q.previews.value)
    }
    @Test fun leavingOrRevokingWhilePromptOpenDiscardsIt() {
        val q=WriteApprovalQueue(3000); val owner=Any(); q.resume(owner)
        val (first,_)=start(q)
        q.pause(owner)
        assertFalse(first.get(2,TimeUnit.SECONDS))
        q.resume(owner); val allowed=AtomicBoolean(true)
        val (second,p)=start(q) {allowed.get()}
        allowed.set(false)
        q.answer(owner,p.id,true)
        assertFalse(second.get(2,TimeUnit.SECONDS)); assertNull(q.previews.value)
    }
    @Test fun timeoutCannotBeConfirmedLater() {
        val q=WriteApprovalQueue(250); val owner=Any(); q.resume(owner)
        val (waiting,p)=start(q)
        assertFalse(waiting.get(2,TimeUnit.SECONDS))
        q.answer(owner,p.id,true)
        assertNull(q.previews.value)
    }
}
