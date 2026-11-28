package com.patmanak.contako.android.account

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountRemovalResponseTest {
    @Test fun removalReturnsBeforeCleanupFinishesAndDeliversItsResultOnce() = runBlocking {
        withTimeout(5_000) {
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val result = CompletableDeferred<Boolean>()
            completeAccountRemoval({
                started.complete(Unit)
                finish.await()
                true
            }) { assertTrue(result.complete(it)) }
            started.await()
            assertFalse(result.isCompleted)
            finish.complete(Unit)
            assertTrue(result.await())
        }
    }

    @Test fun cancellationAndUnavailableRuntimeRefuseRemoval() = runBlocking {
        withTimeout(5_000) {
            val scope = CoroutineScope(Job())
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Boolean>()
            scope.completeAccountRemoval({
                started.complete(Unit)
                CompletableDeferred<Boolean>().await()
            }) { cancelled.complete(it) }
            started.await()
            scope.cancel()
            assertFalse(cancelled.await())
            val failed = CompletableDeferred<Boolean>()
            completeAccountRemoval({ error("synthetic unavailable runtime") }) { failed.complete(it) }
            assertFalse(failed.await())
        }
    }
}
