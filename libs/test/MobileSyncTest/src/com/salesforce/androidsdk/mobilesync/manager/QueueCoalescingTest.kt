/*
 * Copyright (c) 2026-present, salesforce.com, inc.
 * All rights reserved.
 * Redistribution and use of this software in source and binary forms, with or
 * without modification, are permitted provided that the following conditions
 * are met:
 * - Redistributions of source code must retain the above copyright notice, this
 * list of conditions and the following disclaimer.
 * - Redistributions in binary form must reproduce the above copyright notice,
 * this list of conditions and the following disclaimer in the documentation
 * and/or other materials provided with the distribution.
 * - Neither the name of salesforce.com, inc. nor the names of its contributors
 * may be used to endorse or promote products derived from this software without
 * specific prior written permission of salesforce.com, inc.
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 */
package com.salesforce.androidsdk.mobilesync.manager

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.salesforce.androidsdk.mobilesync.app.MobileSyncSDKManager
import com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest.FakeRestClient
import com.salesforce.androidsdk.mobilesync.manager.QueueSyncUpTaskTest.Reply
import com.salesforce.androidsdk.mobilesync.target.QueueSyncUpTarget
import com.salesforce.androidsdk.mobilesync.target.SyncTarget
import com.salesforce.androidsdk.mobilesync.target.SyncUpTarget
import com.salesforce.androidsdk.mobilesync.util.SyncOptions
import com.salesforce.androidsdk.mobilesync.util.SyncQueue
import com.salesforce.androidsdk.mobilesync.util.SyncState
import com.salesforce.androidsdk.mobilesync.util.SyncState.MergeMode
import com.salesforce.androidsdk.mobilesync.util.SyncUpdateCallbackQueue
import com.salesforce.androidsdk.rest.RestRequest
import com.salesforce.androidsdk.smartstore.store.IndexSpec
import com.salesforce.androidsdk.smartstore.store.QuerySpec
import com.salesforce.androidsdk.smartstore.store.SmartStore
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Coalescing of the change queue: `updateLocal` folds an edit into the last entry of the queue when that is a pending
 * UPDATE of the same record that nothing is sending. The replay marks the UPDATEs it sends as in flight, per entry.
 */
@RunWith(AndroidJUnit4::class)
class QueueCoalescingTest {

    private lateinit var store: SmartStore
    private lateinit var manager: SyncManager
    private lateinit var client: FakeRestClient

    @Before
    fun setUp() {
        QueueSyncUpTarget.defaultMaxBatchSize = 1
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
        store = MobileSyncSDKManager.getInstance().getGlobalSmartStore(DB_NAME)
        manager = SyncManager.getInstance(null, null, store)
        client = FakeRestClient()
        manager.restClient = client
        registerRecordSoup(ACCOUNTS)
        registerRecordSoup(CONTACTS)
    }

    @After
    fun tearDown() {
        QueueSyncUpTask.beforeEntryMark = null
        QueueSyncUpTask.afterQueueRead = null
        SyncQueue.beforeEntryMerge = null
        QueueSyncUpTarget.defaultMaxBatchSize = QueueSyncUpTarget.MAX_BATCH_SIZE
        SyncManager.reset()
        MobileSyncSDKManager.getInstance().removeGlobalSmartStore(DB_NAME)
    }

    // region Merge

    @Test
    fun test_givenTwoUpdatesOfARecord_whenUpdateLocal_thenOneEntryWithTheUnionAndTheSecondValueWins() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a", "Phone" to "1")
        val sequence = entries()[0].getLong(SyncQueue.SEQUENCE)

        val saved = manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", "b").put("Fax", "2"))

        val entries = entries()
        assertEquals(1, entries.size)
        assertEquals(sequence, entries[0].getLong(SyncQueue.SEQUENCE))
        assertEquals("""{"Name":"b","Phone":"1","Fax":"2"}""", JSONObject(entries[0].getJSONObject(SyncQueue.CHANGES).toString()).let { sorted(it) })
        assertEquals("b", saved.getString("Name"))
        val row = findRecord(ACCOUNTS, "001A")!!
        assertEquals("b", row.getString("Name"))
        assertEquals("1", row.getString("Phone"))
        assertEquals("2", row.getString("Fax"))
        assertTrue(row.getBoolean(SyncTarget.LOCALLY_UPDATED))
    }

    @Test
    fun test_givenThreeUpdatesOfARecord_whenUpdateLocal_thenOneEntry() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        edit("001A", "Phone" to "1")
        edit("001A", "Fax" to "2")

        assertEquals(1, entries().size)
        assertEquals(3, entries()[0].getJSONObject(SyncQueue.CHANGES).length())
    }

    @Test
    fun test_givenUpdatesOfAThenBThenA_whenUpdateLocal_thenThreeEntries() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        edit("001A", "Name" to "a")
        edit("001B", "Name" to "b")
        edit("001A", "Name" to "a2")

        assertEquals(listOf("001A", "001B", "001A"), entries().map { it.getString(SyncQueue.RECORD_ID) })
    }

    @Test
    fun test_givenCreateOfAnotherRecordBetweenTwoUpdates_whenUpdateLocal_thenThreeEntries() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        manager.createLocal(CONTACTS, contact("local_c"))
        edit("001A", "Name" to "a2")

        assertEquals(listOf("UPDATE", "CREATE", "UPDATE"), entries().map { it.getString(SyncQueue.KIND) })
    }

    @Test
    fun test_givenSameIdInTwoSoups_whenUpdateLocal_thenNotMerged() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(CONTACTS, "001A", type = "Contact")
        edit("001A", "Name" to "a")
        manager.updateLocal(CONTACTS, "001A", JSONObject().put("Name", "c"))

        assertEquals(listOf(ACCOUNTS, CONTACTS), entries().map { it.getString(SyncQueue.SOUP_NAME) })
    }

    @Test
    fun test_givenParkedPreviousUpdate_whenUpdateLocal_thenAppended() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        rewriteEntry(0) { it.put(SyncQueue.STATUS, SyncQueue.Status.PARKED.name) }

        edit("001A", "Phone" to "1")

        assertEquals(listOf("PARKED", "PENDING"), entries().map { it.getString(SyncQueue.STATUS) })
        assertEquals("""{"Name":"a"}""", entries()[0].getJSONObject(SyncQueue.CHANGES).toString())
    }

    @Test
    fun test_givenPreviousUpdateSkippingTheConflictCheck_whenUpdateLocal_thenAppended() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        rewriteEntry(0) { it.put(SyncQueue.SKIP_CONFLICT_CHECK, true) }

        edit("001A", "Phone" to "1")

        assertEquals(2, entries().size)
    }

    @Test
    fun test_givenPreviousEntryIsTheCreateOfTheRecord_whenUpdateLocal_thenAppended() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        edit("local_a", "Phone" to "1")

        assertEquals(listOf("CREATE", "UPDATE"), entries().map { it.getString(SyncQueue.KIND) })
    }

    @Test
    fun test_givenPreviousEntryIsADeleteOfAnotherRecord_whenUpdateLocal_thenAppended() {
        insertCleanRecord(ACCOUNTS, "001A")
        insertCleanRecord(ACCOUNTS, "001B")
        manager.deleteLocal(ACCOUNTS, "001B")
        edit("001A", "Name" to "a")

        assertEquals(listOf("DELETE", "UPDATE"), entries().map { it.getString(SyncQueue.KIND) })
    }

    @Test
    fun test_givenNullInTheSecondUpdate_whenUpdateLocal_thenNullOverrides() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a", "Phone" to "1")

        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Name", JSONObject.NULL))

        val changes = entries().single().getJSONObject(SyncQueue.CHANGES)
        assertTrue(changes.has("Name"))
        assertTrue(changes.isNull("Name"))
        assertEquals("1", changes.getString("Phone"))
        assertTrue(findRecord(ACCOUNTS, "001A")!!.isNull("Name"))
    }

    @Test
    fun test_givenImpreciseFields_whenMerged_thenMarkersFollowTheOverriddenFields() {
        val imprecise = { java.math.BigDecimal("123456789012345.001") }
        // Old marker overridden by a precise value: gone
        insertCleanRecord(ACCOUNTS, "001A")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("AnnualRevenue", imprecise()).put("Name", "x"))
        assertEquals("""["AnnualRevenue"]""", entries().single().getJSONArray(SyncQueue.IMPRECISE_FIELDS).toString())
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("AnnualRevenue", 1.5))
        assertFalse(entries().single().has(SyncQueue.IMPRECISE_FIELDS))

        // The reverse: a precise value overridden by an imprecise one
        insertCleanRecord(ACCOUNTS, "001B")
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("AnnualRevenue", 1.5))
        manager.updateLocal(ACCOUNTS, "001B", JSONObject().put("AnnualRevenue", imprecise()))
        assertEquals("""["AnnualRevenue"]""", entries().last().getJSONArray(SyncQueue.IMPRECISE_FIELDS).toString())

        // The marker of an untouched field is kept
        insertCleanRecord(ACCOUNTS, "001C")
        manager.updateLocal(ACCOUNTS, "001C", JSONObject().put("AnnualRevenue", imprecise()).put("Phone", "1"))
        manager.updateLocal(ACCOUNTS, "001C", JSONObject().put("Phone", "2"))
        assertEquals("""["AnnualRevenue"]""", entries().last().getJSONArray(SyncQueue.IMPRECISE_FIELDS).toString())
        assertEquals(3, entries().size)
    }

    @Test
    fun test_givenCreateAndMergedUpdates_whenDeleteLocal_thenNothingIsQueued() {
        manager.createLocal(ACCOUNTS, account("local_a"))
        edit("local_a", "Phone" to "1")
        edit("local_a", "Phone" to "2")

        manager.deleteLocal(ACCOUNTS, "local_a")

        assertEquals(0, entries().size)
        assertNull(findRecord(ACCOUNTS, "local_a"))
    }

    @Test
    fun test_givenMergedUpdate_whenDeleteLocalOfAServerRecord_thenUpdateAndDeleteEntries() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        edit("001A", "Phone" to "1")

        manager.deleteLocal(ACCOUNTS, "001A")

        assertEquals(listOf("UPDATE", "DELETE"), entries().map { it.getString(SyncQueue.KIND) })
    }

    @Test
    fun test_givenTargetWithAttemptsAndLastError_whenUpdateLocal_thenMergedAndKept() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        rewriteEntry(0) { it.put(SyncQueue.ATTEMPTS, 2).put(SyncQueue.LAST_ERROR, "boom") }

        edit("001A", "Phone" to "1")

        val entry = entries().single()
        assertEquals(2, entry.getInt(SyncQueue.ATTEMPTS))
        assertEquals("boom", entry.getString(SyncQueue.LAST_ERROR))
        assertEquals("PENDING", entry.getString(SyncQueue.STATUS))
        assertEquals(2, entry.getJSONObject(SyncQueue.CHANGES).length())
    }

    @Test
    fun test_givenInvalidChanges_whenUpdateLocal_thenThrownAndNothingMergedOrWritten() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        val queueBefore = queueEntries().toString()
        val rowBefore = findRecord(ACCOUNTS, "001A").toString()

        assertThrows(Exception::class.java) { manager.updateLocal(ACCOUNTS, "001A", JSONObject()) }
        assertThrows(Exception::class.java) { manager.updateLocal(ACCOUNTS, "001A", JSONObject().put(SyncTarget.LOCAL, true)) }
        assertThrows(Exception::class.java) { manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("LastModifiedDate", "x")) }
        assertThrows(Exception::class.java) { manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Phone", "1").put("_soupX", 1)) }
        assertThrows(Exception::class.java) { manager.updateLocal(ACCOUNTS, "nope", JSONObject().put("Phone", "1")) }

        assertEquals(queueBefore, queueEntries().toString())
        assertEquals(rowBefore, findRecord(ACCOUNTS, "001A").toString())
    }

    @Test
    fun test_givenFailureWhileUpdatingTheEntry_whenUpdateLocal_thenRolledBack() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        val queueBefore = queueEntries().toString()
        val rowBefore = findRecord(ACCOUNTS, "001A").toString()
        SyncQueue.beforeEntryMerge = { throw IllegalStateException("injected") }

        assertThrows(Exception::class.java) { manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("Phone", "1")) }

        SyncQueue.beforeEntryMerge = null
        assertEquals(queueBefore, queueEntries().toString())
        assertEquals(rowBefore, findRecord(ACCOUNTS, "001A").toString())
    }

    // endregion

    // region Replay

    @Test
    fun test_givenMergedEntry_whenSyncUp_thenOnePatchWithTheMergedFieldsAndRecordClean() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a", "Phone" to "1")
        edit("001A", "Name" to "b")
        val bodies = mutableListOf<JSONObject>()
        client.onRequest = { bodies.add(it.requestBodyAsJson) }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf("PATCH Account/001A"), client.requestLines())
        assertEquals("b", bodies.single().getString("Name"))
        assertEquals("1", bodies.single().getString("Phone"))
        assertEquals(0, entries().size)
        assertFalse(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCAL))
    }

    @Test
    fun test_givenMergeBetweenTheReadAndTheMark_whenSyncUp_thenTheReplayRestartsAndSendsTheMergedChanges() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        var marks = 0
        QueueSyncUpTask.beforeEntryMark = {
            if (++marks == 1) edit("001A", "Phone" to "9")
        }
        val bodies = mutableListOf<JSONObject>()
        client.onRequest = { bodies.add(it.requestBodyAsJson) }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(2, marks)
        assertEquals(1, bodies.size)
        assertEquals("a", bodies[0].getString("Name"))
        assertEquals("9", bodies[0].getString("Phone"))
        assertEquals(0, entries().size)
        assertFalse(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCAL))
    }

    @Test
    fun test_givenMergeThatOnlyChangesThePrecision_whenSyncUp_thenTheReplayRestarts() {
        insertCleanRecord(ACCOUNTS, "001A")
        manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("AnnualRevenue", java.math.BigDecimal("123456789012345.001")))
        assertTrue(entries().single().has(SyncQueue.IMPRECISE_FIELDS))
        var marks = 0
        QueueSyncUpTask.beforeEntryMark = {
            // Same persisted value, no marker anymore: the changes alone do not tell
            if (++marks == 1) manager.updateLocal(ACCOUNTS, "001A", JSONObject().put("AnnualRevenue", 1.23456789012345E14))
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(2, marks)
    }

    @Test
    fun test_givenEditWhileTheUpdateIsInFlight_whenSyncUp_thenNewEntryStaysPendingAndNextSyncSendsItOnce() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        var inFlight = -1
        client.onRequest = {
            if (inFlight < 0) {
                inFlight = SyncQueue.inFlightEntryCount(store)
                edit("001A", "Phone" to "1")
            }
        }

        val first = runQueueSync()

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(1, inFlight)
        assertEquals(1, entries().size)
        assertEquals("PENDING", entries()[0].getString(SyncQueue.STATUS))
        assertEquals("""{"Phone":"1"}""", entries()[0].getJSONObject(SyncQueue.CHANGES).toString())
        assertTrue(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCALLY_UPDATED))

        val bodies = mutableListOf<JSONObject>()
        client.onRequest = { bodies.add(it.requestBodyAsJson) }
        val second = runQueueSync()
        val third = runQueueSync()

        assertEquals(SyncState.Status.DONE, second.status)
        assertEquals(SyncState.Status.DONE, third.status)
        assertEquals(1, bodies.size)
        assertEquals("1", bodies[0].getString("Phone"))
        assertFalse(bodies[0].has("Name"))
        assertEquals(0, entries().size)
        assertFalse(findRecord(ACCOUNTS, "001A")!!.getBoolean(SyncTarget.LOCAL))
    }

    @Test
    fun test_givenTwoEditsWhileTheUpdateIsInFlight_whenSyncUp_thenTheSecondMergesIntoTheFirstNewEntry() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        var done = false
        client.onRequest = {
            if (!done) {
                done = true
                edit("001A", "Phone" to "2")
                edit("001A", "Phone" to "3", "Fax" to "1")
            }
        }

        runQueueSync()

        val entry = entries().single()
        assertEquals("""{"Phone":"3","Fax":"1"}""", sorted(entry.getJSONObject(SyncQueue.CHANGES), listOf("Phone", "Fax")))
        assertEquals("PENDING", entry.getString(SyncQueue.STATUS))
    }

    @Test
    fun test_givenReplayOutcomes_whenDone_thenNoRegistrationIsLeft() {
        // Success
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        runQueueSync()
        assertEquals(0, SyncQueue.inFlightEntryCount(store))

        // Permanent error
        edit("001A", "Name" to "b")
        client.responder = { Reply(400, "bad") }
        runQueueSync()
        assertEquals(0, SyncQueue.inFlightEntryCount(store))

        // Transport failure
        insertCleanRecord(ACCOUNTS, "001B")
        edit("001B", "Name" to "b")
        client.responder = { Reply(503, "down") }
        runQueueSync()
        assertEquals(0, SyncQueue.inFlightEntryCount(store))

        // Entry removed while the request is in flight
        insertCleanRecord(ACCOUNTS, "001C")
        client.responder = null
        queueEntries().let { q -> for (i in 0 until q.length()) store.delete(SyncQueue.QUEUE_SOUP, q.getJSONObject(i).getLong(SmartStore.SOUP_ENTRY_ID)) }
        edit("001C", "Name" to "c")
        client.onRequest = { r ->
            if (r.path.endsWith("001C")) {
                assertEquals(1, SyncQueue.inFlightEntryCount(store))
                queueEntries().let { q -> for (i in 0 until q.length()) store.delete(SyncQueue.QUEUE_SOUP, q.getJSONObject(i).getLong(SmartStore.SOUP_ENTRY_ID)) }
            }
        }
        runQueueSync()
        assertEquals(0, SyncQueue.inFlightEntryCount(store))
    }

    // endregion

    // region Held conflict lookup

    @Test
    fun test_givenMergeWhileTheConflictLookupIsInFlight_whenItAddsAReferenceToAParkedRecord_thenTheReplayRestartsAndParksTheEntry() {
        manager.createLocal(ACCOUNTS, account("local_p"))
        rewriteEntry(0) { it.put(SyncQueue.STATUS, SyncQueue.Status.PARKED.name) }
        insertCleanRecord(CONTACTS, "003C", type = "Contact", modDate = LOCAL_TS)
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "x"))
        var merged = false
        client.responder = { if (it.method == RestRequest.RestMethod.GET) Reply(200, """{"LastModifiedDate":"$OLDER_TS"}""") else null }
        client.onRequest = {
            if (it.method == RestRequest.RestMethod.GET && !merged) {
                merged = true
                manager.updateLocal(CONTACTS, "003C", JSONObject().put("AccountId", "local_p"))
            }
        }

        runQueueSync()

        assertTrue(merged)
        assertTrue(client.requestLines().none { it.startsWith("PATCH") })
        assertEquals(listOf("PARKED", "PARKED"), entries().map { it.getString(SyncQueue.STATUS) })
    }

    @Test
    fun test_givenMergeWhileTheLookupIsInFlight_whenItAnswersAConflictOrAnError_thenTheOutcomeIsNotAppliedAndTheReplayRestarts() {
        for (first in listOf(Reply(200, """{"LastModifiedDate":"$NEWER_TS"}"""), Reply(404, "[]"), Reply(400, "bad"))) {
            SyncManager.reset()
            store = MobileSyncSDKManager.getInstance().getGlobalSmartStore(DB_NAME)
            for (name in listOf(SyncQueue.QUEUE_SOUP)) if (store.hasSoup(name)) store.clearSoup(name)
            store.clearSoup(CONTACTS)
            manager = SyncManager.getInstance(null, null, store)
            client = FakeRestClient()
            manager.restClient = client
            insertCleanRecord(CONTACTS, "003C", type = "Contact", modDate = LOCAL_TS)
            manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "x"))
            var lookups = 0
            client.responder = {
                if (it.method == RestRequest.RestMethod.GET) {
                    if (++lookups == 1) first else Reply(200, """{"LastModifiedDate":"$OLDER_TS"}""")
                } else {
                    null
                }
            }
            client.onRequest = {
                if (it.method == RestRequest.RestMethod.GET && lookups == 0) manager.updateLocal(CONTACTS, "003C", JSONObject().put("Phone", "1"))
            }

            val sync = runQueueSync()

            assertEquals(first.status.toString(), SyncState.Status.DONE, sync.status)
            assertEquals(first.status.toString(), 2, lookups)
            assertEquals(first.status.toString(), listOf("GET Contact/003C", "GET Contact/003C", "PATCH Contact/003C").size, client.requests.size)
            assertEquals(first.status.toString(), 0, entries().size)
            assertEquals("1", client.requests.last().requestBodyAsJson.getString("Phone"))
        }
    }

    @Test
    fun test_givenMergeWhileTheLookupIsInFlight_whenTheLookupFailsInTransport_thenNoAttemptAndTheReplayRestarts() {
        insertCleanRecord(CONTACTS, "003C", type = "Contact", modDate = LOCAL_TS)
        manager.updateLocal(CONTACTS, "003C", JSONObject().put("LastName", "x"))
        var lookups = 0
        client.responder = {
            if (it.method == RestRequest.RestMethod.GET) {
                if (++lookups == 1) throw java.io.IOException("down") else Reply(200, """{"LastModifiedDate":"$OLDER_TS"}""")
            } else {
                null
            }
        }
        client.onRequest = {
            if (it.method == RestRequest.RestMethod.GET && lookups == 0) manager.updateLocal(CONTACTS, "003C", JSONObject().put("Phone", "1"))
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(2, lookups)
        assertEquals("1", client.requests.last().requestBodyAsJson.getString("Phone"))
        assertEquals(0, entries().size)
    }

    // endregion

    // region OVERWRITE recovery

    @Test
    fun test_givenMergedEntryWithAFieldOutsideTheFieldlist_when404UnderOverwrite_thenParkedAndNothingRecreated() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        edit("001A", "Phone" to "1")
        client.responder = { if (it.method == RestRequest.RestMethod.PATCH) Reply(404, """[{"errorCode":"NOT_FOUND"}]""") else null }

        runQueueSync(SyncOptions.optionsForSyncUp(listOf("Name"), MergeMode.OVERWRITE))

        assertEquals(listOf("PATCH Account/001A"), client.requestLines())
        assertEquals(listOf("PARKED"), entries().map { it.getString(SyncQueue.STATUS) })
    }

    @Test
    fun test_givenEditWhileTheRecreateIsInFlight_when404UnderOverwrite_thenAppendedRemappedAndSentOnceByTheNextSync() {
        insertCleanRecord(ACCOUNTS, "001A")
        edit("001A", "Name" to "a")
        client.nextIds.add("001NEW")
        client.responder = { if (it.method == RestRequest.RestMethod.PATCH && it.path.endsWith("001A")) Reply(404, """[{"errorCode":"NOT_FOUND"}]""") else null }
        var held = -1
        client.onRequest = {
            if (it.method == RestRequest.RestMethod.POST) {
                held = SyncQueue.inFlightEntryCount(store)
                edit("001A", "Phone" to "2")
            }
        }
        val options = SyncOptions.optionsForSyncUp(listOf("Name", "Phone"), MergeMode.OVERWRITE)

        val first = runQueueSync(options)

        assertEquals(SyncState.Status.DONE, first.status)
        assertEquals(1, held)
        assertEquals(0, SyncQueue.inFlightEntryCount(store))
        val entry = entries().single()
        assertEquals("001NEW", entry.getString(SyncQueue.RECORD_ID))
        assertEquals("PENDING", entry.getString(SyncQueue.STATUS))

        client.responder = null
        client.onRequest = null
        runQueueSync(options)
        runQueueSync(options)

        assertEquals(1, client.requestLines().count { it == "PATCH Account/001NEW" })
        assertEquals(0, entries().size)
    }

    // endregion

    // region Batched replay

    @Test
    fun test_givenMergedEntriesOfSeveralRecords_whenBatchedSyncUp_thenOneEntryPerRecordInOneRequestAndLaterEditAppended() {
        QueueSyncUpTarget.defaultMaxBatchSize = QueueSyncUpTarget.MAX_BATCH_SIZE
        for (id in listOf("001A", "001B", "001C")) {
            insertCleanRecord(ACCOUNTS, id)
            edit(id, "Name" to "n1-$id")
            edit(id, "Phone" to "1")
        }
        assertEquals(3, entries().size)
        val calls = mutableListOf<List<String>>()
        val bodies = HashMap<String, JSONObject>()
        var edited = false
        client.responder = { request ->
            val subs = request.requestBodyAsJson.getJSONArray("compositeRequest")
            calls.add((0 until subs.length()).map { k -> subs.getJSONObject(k).let { "${it.getString("method")} ${it.getString("url").substringAfter("/sobjects/")}" } })
            for (k in 0 until subs.length()) subs.getJSONObject(k).let { bodies[it.getString("url").substringAfterLast("/")] = it.getJSONObject("body") }
            if (!edited) {
                edited = true
                assertEquals(3, SyncQueue.inFlightEntryCount(store))
                edit("001A", "Fax" to "9")
            }
            val out = JSONArray()
            for (k in 0 until subs.length()) {
                out.put(
                    JSONObject().put("body", JSONObject.NULL).put("httpHeaders", JSONObject()).put("httpStatusCode", 204)
                        .put("referenceId", subs.getJSONObject(k).getString("referenceId"))
                )
            }
            Reply(200, JSONObject().put("compositeResponse", out).toString())
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertEquals(listOf(listOf("PATCH Account/001A", "PATCH Account/001B", "PATCH Account/001C")), calls)
        assertEquals(0, SyncQueue.inFlightEntryCount(store))
        // Every payload carries both edits of its record, and the edit made while it was sent is not in it
        for (id in listOf("001A", "001B", "001C")) {
            assertEquals("n1-$id", bodies.getValue(id).getString("Name"))
            assertEquals("1", bodies.getValue(id).getString("Phone"))
            assertFalse(bodies.getValue(id).has("Fax"))
        }
        val left = entries().single()
        assertEquals("001A", left.getString(SyncQueue.RECORD_ID))
        assertEquals("""{"Fax":"9"}""", left.getJSONObject(SyncQueue.CHANGES).toString())
    }

    @Test
    fun test_givenMergeIntoTheTailOfABatchAfterItWasBuilt_whenBatchedSyncUp_thenStalePayloadNeverSentAndRebuiltOneSentOnce() {
        QueueSyncUpTarget.defaultMaxBatchSize = QueueSyncUpTarget.MAX_BATCH_SIZE
        for (id in listOf("001A", "001B", "001C")) {
            insertCleanRecord(ACCOUNTS, id)
            edit(id, "Name" to "n1-$id")
        }
        // The batch is built from these three entries; the tail one takes another edit before the dispatch
        var merged = false
        QueueSyncUpTask.beforeEntryMark = {
            if (!merged) {
                merged = true
                edit("001C", "Fax" to "9")
            }
        }
        val calls = mutableListOf<List<JSONObject>>()
        client.responder = { request ->
            val subs = request.requestBodyAsJson.getJSONArray("compositeRequest")
            calls.add((0 until subs.length()).map { subs.getJSONObject(it) })
            val out = JSONArray()
            for (k in 0 until subs.length()) {
                out.put(
                    JSONObject().put("body", JSONObject.NULL).put("httpHeaders", JSONObject()).put("httpStatusCode", 204)
                        .put("referenceId", subs.getJSONObject(k).getString("referenceId"))
                )
            }
            Reply(200, JSONObject().put("compositeResponse", out).toString())
        }

        val sync = runQueueSync()

        assertEquals(SyncState.Status.DONE, sync.status)
        assertTrue(merged)
        // The stale batch was abandoned before anything was sent: one request, with the merged payload, sent once
        assertEquals(1, calls.size)
        assertEquals(3, calls[0].size)
        assertEquals(1, calls[0].count { it.getString("url").endsWith("001C") })
        val tail = calls[0].single { it.getString("url").endsWith("001C") }.getJSONObject("body")
        assertEquals("n1-001C", tail.getString("Name"))
        assertEquals("9", tail.getString("Fax"))
        assertEquals(0, entries().size)
        assertEquals(0, SyncQueue.inFlightEntryCount(store))
        assertFalse(findRecord(ACCOUNTS, "001C")!!.getBoolean(SyncTarget.LOCAL))
    }

    // endregion

    // region Helpers

    private fun edit(id: String, vararg values: Pair<String, String>) {
        val changes = JSONObject()
        values.forEach { (k, v) -> changes.put(k, v) }
        manager.updateLocal(ACCOUNTS, id, changes)
    }

    private fun entries(): List<JSONObject> = queueEntries().let { q -> (0 until q.length()).map { q.getJSONObject(it) } }

    private fun rewriteEntry(index: Int, change: (JSONObject) -> Unit) {
        val entry = entries()[index]
        change(entry)
        store.update(SyncQueue.QUEUE_SOUP, entry, entry.getLong(SmartStore.SOUP_ENTRY_ID))
    }

    /** The JSON text of [json] with its keys in the given order (the order of insertion by default) */
    private fun sorted(json: JSONObject, order: List<String>? = null): String {
        val keys = order ?: listOf("Name", "Phone", "Fax")
        return "{" + keys.filter { json.has(it) }.joinToString(",") { "\"$it\":${JSONObject.quote(json.get(it).toString())}" } + "}"
    }

    private fun runQueueSync(
        options: SyncOptions = SyncOptions.optionsForSyncUp(emptyList(), MergeMode.LEAVE_IF_CHANGED),
    ): SyncState {
        val sync = manager.createSyncUp(QueueSyncUpTarget() as SyncUpTarget, options, SyncQueue.QUEUE_SOUP, null)
        val callbacks = SyncUpdateCallbackQueue(sync.id)
        manager.runSync(sync, callbacks)
        while (true) {
            val state = callbacks.getNextSyncUpdate(sync.id)
            if (state.status != SyncState.Status.RUNNING && state.status != SyncState.Status.NEW) return state
        }
    }

    private fun findRecord(soupName: String, id: String): JSONObject? =
        store.query(QuerySpec.buildExactQuerySpec(soupName, "Id", id, null, null, 10), 0).optJSONObject(0)

    private fun queueEntries(): JSONArray = store.query(
        QuerySpec.buildAllQuerySpec(SyncQueue.QUEUE_SOUP, SyncQueue.SEQUENCE, QuerySpec.Order.ascending, 100),
        0
    )

    private fun insertCleanRecord(soup: String, id: String, type: String = "Account", modDate: String? = null) {
        val record = JSONObject()
            .put("Id", id)
            .put("Name", "name-$id")
            .put("attributes", JSONObject().put("type", type))
            .put(SyncTarget.LOCAL, false)
            .put(SyncTarget.LOCALLY_CREATED, false)
            .put(SyncTarget.LOCALLY_UPDATED, false)
            .put(SyncTarget.LOCALLY_DELETED, false)
        modDate?.let { record.put("LastModifiedDate", it) }
        store.create(soup, record)
    }

    private fun registerRecordSoup(name: String) {
        store.registerSoup(
            name,
            arrayOf(
                IndexSpec("Id", SmartStore.Type.string),
                IndexSpec("Name", SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCAL, SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCALLY_CREATED, SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCALLY_UPDATED, SmartStore.Type.string),
                IndexSpec(SyncTarget.LOCALLY_DELETED, SmartStore.Type.string),
            )
        )
    }

    private fun account(id: String) = JSONObject()
        .put("Id", id)
        .put("Name", "name-$id")
        .put("attributes", JSONObject().put("type", "Account"))

    private fun contact(id: String) = JSONObject()
        .put("Id", id)
        .put("LastName", "last-$id")
        .put("attributes", JSONObject().put("type", "Contact"))

    companion object {
        /**
         * Queues an edit as an entry of its own, as when the previous entry of the record is being sent (consecutive edits of
         * a record are merged into one entry otherwise): for the tests about several entries of one record.
         */
        fun updateAsNewEntry(store: SmartStore, manager: SyncManager, soupName: String, id: String, changes: JSONObject) {
            val rows = store.query(
                QuerySpec.buildAllQuerySpec(SyncQueue.QUEUE_SOUP, SyncQueue.SEQUENCE, QuerySpec.Order.descending, 1),
                0
            )
            val last = rows.optJSONObject(0)?.getLong(SmartStore.SOUP_ENTRY_ID)
            if (last != null) SyncQueue.markEntryInFlight(store, last)
            try {
                manager.updateLocal(soupName, id, changes)
            } finally {
                if (last != null) SyncQueue.clearEntryInFlight(store, last)
            }
        }

        private const val DB_NAME = "queueCoalescingTestDb"
        private const val ACCOUNTS = "accounts"
        private const val CONTACTS = "contacts"
        private const val OLDER_TS = "2024-01-01T10:00:00.000+0000"
        private const val LOCAL_TS = "2024-01-02T10:00:00.000+0000"
        private const val NEWER_TS = "2024-01-03T10:00:00.000+0000"
    }

    // endregion
}
