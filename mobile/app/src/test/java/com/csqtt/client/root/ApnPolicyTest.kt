package com.csqtt.client.root

import org.junit.Assert.*
import org.junit.Test

class ApnPolicyTest {
    private var sim = DataSim(7, 1)
    private var auth = -1
    private var id = 42
    private val saved = mutableMapOf<String, Int>()
    private val writes = mutableListOf<String>()
    private var persist = true
    private var providerIgnores = false
    private var permissionDenied = false

    private fun sample() = "Row: 0 _id=$id, numeric=25011, apn=internet.yota, authtype=$auth, " +
        "edited=0, carrier_enabled=1, user_editable=1, type=default, supl"

    private fun service() = ApnController({ sim }, { cmd ->
        if (permissionDenied) throw ApnFailure(ApnIssue.ROOT)
        if (" query " in cmd) {
            assertTrue(cmd.contains("/preferapn/subId/${sim.id} "))
            assertFalse(cmd.contains("password"))
            assertFalse(cmd.contains(":user:"))
            sample()
        } else {
            assertTrue(cmd.contains(" update "))
            assertTrue(cmd.contains("_id=$id AND numeric='25011' AND apn='internet.yota'"))
            assertTrue(cmd.contains("AND authtype=$auth AND edited=0"))
            assertTrue(cmd.endsWith("--bind edited:i:0"))
            assertTrue(saved.isNotEmpty())
            writes += cmd
            if (!providerIgnores) auth = cmd.substringAfter("authtype:i:").substringBefore(' ').toInt()
            ""
        }
    }, object : AuthHistory {
        override fun original(key: String) = saved[key]
        override fun store(key: String, auth: Int?): Boolean {
            if (!persist) return false
            if (auth == null) saved.remove(key) else saved[key] = auth
            return true
        }
    })

    private fun fails(issue: ApnIssue, block: () -> Unit) =
        assertEquals(issue, assertThrows(ApnFailure::class.java, block).issue)

    @Test fun cycleAndRestoreAfterRestart() {
        val service = service()
        var state = service.inspect()
        for (next in 0..3) {
            state = service.apply(state, next)
            assertEquals(next, state.row.auth)
            assertEquals(-1, state.original)
        }
        val fresh = service()
        val restored = fresh.apply(fresh.inspect(), null)
        assertEquals(-1, restored.row.auth)
        assertNull(restored.original)
        assertTrue(saved.isEmpty())
        assertEquals(5, writes.size)
    }

    @Test fun explicitNoneIsDifferentFromCarrierDefault() {
        auth = 0
        val s = service()
        val edited = s.apply(s.inspect(), 2)
        assertEquals(0, edited.original)
        assertEquals(0, s.apply(edited, null).row.auth)
    }

    @Test fun noOpDoesNotWrite() {
        auth = 3
        val s = service()
        s.apply(s.inspect(), 3)
        assertTrue(saved.isEmpty() && writes.isEmpty())
    }

    @Test fun simChangeAndRowChangeRejectStaleConfirmation() {
        val s = service()
        val old = s.inspect()
        sim = DataSim(8, 0)
        fails(ApnIssue.CHANGED) { s.apply(old, 1) }
        sim = old.row.sim
        id = 43
        fails(ApnIssue.CHANGED) { s.apply(old, 1) }
        assertTrue(writes.isEmpty())
    }

    @Test fun externalChangeRejectsStaleConfirmation() {
        val s = service()
        val old = s.inspect()
        auth = 3
        fails(ApnIssue.CHANGED) { s.apply(old, 1) }
        assertTrue(writes.isEmpty())
    }

    @Test fun cannotWriteWithoutBackup() {
        persist = false
        val s = service()
        fails(ApnIssue.STORAGE) { s.apply(s.inspect(), 1) }
        assertTrue(writes.isEmpty())
    }

    @Test fun rootDenied() {
        val s = service()
        val row = s.inspect()
        permissionDenied = true
        fails(ApnIssue.ROOT) { s.apply(row, 2) }
        assertTrue(writes.isEmpty())
    }

    @Test fun verifyDetectsSilentFailure() {
        providerIgnores = true
        val s = service()
        fails(ApnIssue.VERIFY) { s.apply(s.inspect(), 2) }
        assertEquals(-1, saved.values.single())
        assertEquals(-1, s.inspect().row.auth)
    }

    @Test fun backupDoesNotFollowOtherRowsOrSims() {
        val s = service()
        s.apply(s.inspect(), 1)
        id++
        assertNull(s.inspect().original)
        id--
        sim = DataSim(3, 0)
        assertNull(s.inspect().original)
    }

    @Test fun rejectInvalidResults() {
        fails(ApnIssue.NO_SIM) { DataSim(-1, 0) }
        fails(ApnIssue.NO_SIM) { DataSim(Int.MAX_VALUE, -1) }
        fails(ApnIssue.NO_APN) { ApnCommands.parse(sim, "No result found.") }
        fails(ApnIssue.AMBIGUOUS) { ApnCommands.parse(sim, sample() + "\n" + sample().replace("Row: 0", "Row: 1")) }
        fails(ApnIssue.READ_ONLY) { ApnCommands.parse(sim, sample().replace("user_editable=1", "user_editable=0")) }
        for (bad in listOf(
            sample().replace("default, supl", "ims,mms"), sample().replace("authtype=-1", "authtype=4"),
            sample().replace("internet.yota", "bad'quote"), sample().replace("25011", "unknown"),
            sample().replace("internet.yota", "bad\$name"), sample().replace("internet.yota", "bad;name")
        )) fails(ApnIssue.UNSUPPORTED) { ApnCommands.parse(sim, bad) }
        val s = service()
        for (target in listOf(-1, 4, Int.MAX_VALUE)) fails(ApnIssue.UNSUPPORTED) { s.apply(s.inspect(), target) }
        assertTrue(writes.isEmpty())
    }

    @Test fun lossOfPermissionToChangeBeforeWriteCancelsTheTrial() {
        auth = 0
        val s = service()
        val old = s.inspect()
        fails(ApnIssue.CHANGED) { s.apply(old, 1) { false } }
        assertTrue(writes.isEmpty())
        assertEquals(old, s.inspect())
    }

    @Test fun trialRollbackPreservesAnExistingUserBackup() {
        val s = service()
        val original = s.inspect()
        val explicit = s.apply(original, 0)
        val trial = s.apply(explicit, 1)
        val back = s.apply(trial, 0)
        assertEquals(explicit, back)
        assertEquals(-1, back.original)
        assertEquals(original, s.apply(back, null))
    }
}
