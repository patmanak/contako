package com.patmanak.contako.data.proton

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class ProtonSessionSchemaCompatibilityTest {
    @Test fun theReleasedSessionSchemaCannotBeReplacedByAnIncompatibleCoreUpdate() {
        // Room exports into the source tree during KSP. A changed v1 identity would make
        // already installed account databases unreadable even if a new installation works.
        val path = "schemas/com.patmanak.contako.data.proton.ProtonGateCDatabase/1.json"
        val schema = listOf(File(path), File("app", path)).first(File::isFile)
        val database = Json.parseToJsonElement(schema.readText()).jsonObject.getValue("database").jsonObject
        assertEquals(1, database.getValue("version").jsonPrimitive.int)
        assertEquals("A new schema needs a new version and a tested migration from v1",
            "33bb971feb06482ce8ee66fb256c362d", database.getValue("identityHash").jsonPrimitive.content)
    }
}
