package au.com.webauth

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceIdentityRulesTest {

    @Test fun releaseBuildAcceptsOnlyThePublishedCertificate() {
        val comsend = "84288A0ADBFC6CB3BB3ED3D5B3364BA9ABE3521B12AF6C3E61A8C6625D4849A2"
        val comsendPlay = "AF9FB764D432EEB2335A7498DAEE93DE8EBEB127AFF51CAB202BA0E5BE78C027"
        val cpdPlay = "B46D37BE7376D7D9D4CFBFAF70839BE5CB353AB248D612F0BFCA60050D4A6F94"
        assertTrue(ServiceIdentityRules.isPackageAllowed("au.com.comsend.mobile", comsend, false))
        assertTrue(ServiceIdentityRules.isPackageAllowed("au.com.comsend.mobile", comsendPlay, false))
        assertTrue(ServiceIdentityRules.isPackageAllowed("au.com.whiterabbit.learn", cpdPlay, false))
        assertFalse(ServiceIdentityRules.isPackageAllowed("au.com.comsend.mobile", "00".repeat(32), false))
        assertFalse(ServiceIdentityRules.isPackageAllowed("com.example.other", comsend, false))
    }

    @Test fun debugBuildStillRequiresAnAllowedPackage() {
        assertTrue(ServiceIdentityRules.isPackageAllowed("au.com.comsend.mobile", "00".repeat(32), true))
        assertFalse(ServiceIdentityRules.isPackageAllowed("com.example.other", "00".repeat(32), true))
    }

    @Test fun certificateNormalisationAcceptsColonsAndLowercase() {
        assertEquals(
            "84288A0ADBFC6CB3BB3ED3D5B3364BA9ABE3521B12AF6C3E61A8C6625D4849A2",
            ServiceIdentityRules.normaliseCert("84:28:8a:0a:db:fc:6c:b3:bb:3e:d3:d5:b3:36:4b:a9:ab:e3:52:1b:12:af:6c:3e:61:a8:c6:62:5d:48:49:a2"),
        )
    }

    @Test fun mergeFillsOnlyBlankFields() {
        val identity = ServiceIdentity(
            email = "ian@white-rabbit.com.au",
            name = "Ian J Smillie",
            firm = "",
            role = "",
            jurisdiction = "QLD",
            verified = true,
            verificationLevel = "practitioner_verified",
        )
        val merged = identity.mergeMissing(
            JSONObject()
                .put("name", "Attacker")
                .put("firm", "White Rabbit")
                .put("role", "owner")
                .put("jurisdiction", "NSW")
        )
        assertEquals("Ian J Smillie", merged.name)
        assertEquals("White Rabbit", merged.firm)
        assertEquals("owner", merged.role)
        assertEquals("QLD", merged.jurisdiction)
        assertEquals(listOf("admission_number"), merged.missingFields())
    }

    @Test fun comsendJsonListsMissingFields() {
        val identity = ServiceIdentity(email = "ian@white-rabbit.com.au", name = "Ian J Smillie")
        val o = JSONObject(identity.toComsendJson())
        assertEquals(1, o.getInt("v"))
        assertEquals("comsend", o.getString("service"))
        assertEquals(listOf("firm", "role", "jurisdiction", "admission_number"), o.getJSONArray("missing").toList())
    }

    // --- Review fixes, December 2026 ---

    @Test fun eachBridgeMethodIsScopedToItsCompanion() {
        val comsend = "au.com.comsend.mobile"
        val cpd = "au.com.whiterabbit.learn"
        assertTrue(ServiceIdentityRules.isPackageAllowedForMethod(comsend, ServiceIdentityRules.METHOD_IDENTITY))
        assertTrue(ServiceIdentityRules.isPackageAllowedForMethod(comsend, ServiceIdentityRules.METHOD_SYNC))
        assertFalse(ServiceIdentityRules.isPackageAllowedForMethod(comsend, ServiceIdentityRules.METHOD_CLAIM))
        assertTrue(ServiceIdentityRules.isPackageAllowedForMethod(cpd, ServiceIdentityRules.METHOD_CLAIM))
        assertFalse(ServiceIdentityRules.isPackageAllowedForMethod(cpd, ServiceIdentityRules.METHOD_IDENTITY))
        assertFalse(ServiceIdentityRules.isPackageAllowedForMethod(cpd, ServiceIdentityRules.METHOD_SYNC))
        assertFalse(ServiceIdentityRules.isPackageAllowedForMethod(null, ServiceIdentityRules.METHOD_SYNC))
    }

    @Test fun overLongFieldIsRefusedOnWriteSoTheRecordStaysReadable() {
        val identity = ServiceIdentity(name = "Ian J Smillie", verified = true, verificationLevel = "practitioner_verified")
        // Used to be accepted (limit 120) and then make the stored record unreadable (limit 8).
        try {
            identity.mergeMissing(JSONObject().put("jurisdiction", "QUEENSLAND"))
            org.junit.Assert.fail("a 10-character jurisdiction must be refused")
        } catch (_: IllegalArgumentException) {
        }
        val stored = JSONObject(identity.toStorageJson()).put("jurisdiction", "QUEENSLAND").toString()
        val back = ServiceIdentity.fromStorage(stored)
        assertEquals("Ian J Smillie", back?.name)   // one bad field no longer wipes the record
        assertEquals("", back?.jurisdiction)
        assertTrue(back!!.verified)
    }

    @Test fun mergeMarksFilledFieldsSelfAssertedAndDoesNotChurnSource() {
        val identity = ServiceIdentity(name = "Ian J Smillie", source = "documents", verified = true)
        val once = identity.mergeMissing(JSONObject().put("firm", "Typed Firm"))
        assertEquals("documents+comsend", once.source)
        assertEquals(setOf("firm"), once.selfAsserted)
        val o = JSONObject(once.toComsendJson())
        assertEquals(listOf("firm"), o.getJSONArray("self_asserted").toList())
        // Nothing left to fill: record unchanged, source not extended again.
        val twice = once.mergeMissing(JSONObject().put("firm", "Other Firm"))
        assertEquals(once, twice)
        assertEquals("documents+comsend", ServiceIdentityRules.normaliseSource("documents+comsend+comsend"))
        val back = ServiceIdentity.fromStorage(once.toStorageJson())
        assertEquals(setOf("firm"), back?.selfAsserted)
    }

    @Test fun signalNumberIsAlwaysMasked() {
        assertEquals("•••• ••• 678", ServiceIdentityRules.maskNumber("+61 412 345 678"))
        assertEquals("•••• ••• 678", ServiceIdentityRules.maskNumber("•••• ••• 678"))
        assertEquals("", ServiceIdentityRules.maskNumber("12"))
        assertEquals("", ServiceIdentityRules.maskNumber(""))
    }

    private fun org.json.JSONArray.toList(): List<String> =
        (0 until length()).map { getString(it) }
}
