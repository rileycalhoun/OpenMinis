package com.openminis.app.sandbox.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [T-code-mode-vm-migration] Server-field parsing and model-path mapping.
 * Both are pure so they run on the JVM; both guard the same failure class —
 * connecting to, or writing to, somewhere other than what was asked for.
 */
class VmConnectionTest {

    @Test
    fun `bare host gets the sandboxd default port`() {
        assertEquals("100.79.15.104:8787", VmServerAddress.normalize("100.79.15.104"))
        assertEquals("ch-lax-01:8787", VmServerAddress.normalize("ch-lax-01"))
    }

    @Test
    fun `explicit port and scheme are accepted`() {
        assertEquals("100.79.15.104:8787", VmServerAddress.normalize("100.79.15.104:8787"))
        assertEquals("host.example:9000", VmServerAddress.normalize("http://host.example:9000/"))
        assertEquals("host.example:8787", VmServerAddress.normalize(" ws://host.example "))
    }

    @Test
    fun `paths credentials and junk are rejected`() {
        assertNull(VmServerAddress.normalize(""))
        assertNull(VmServerAddress.normalize("host.example/path"))
        assertNull(VmServerAddress.normalize("user@host.example"))
        assertNull(VmServerAddress.normalize("host example"))
        assertNull(VmServerAddress.normalize("host.example:0"))
        assertNull(VmServerAddress.normalize("host.example:99999"))
        assertNull(VmServerAddress.normalize("host.example:abc"))
    }

    @Test
    fun `guest paths map into the session workspace`() {
        assertEquals("workspace/data.csv", VmPaths.mapToSessionRelative("/var/minis/workspace/data.csv"))
        assertEquals("attachments/a.png", VmPaths.mapToSessionRelative("/var/minis/attachments/a.png"))
        assertEquals("", VmPaths.mapToSessionRelative("/var/minis"))
        assertEquals("notes.md", VmPaths.mapToSessionRelative("notes.md"))
        assertEquals("a/b.txt", VmPaths.mapToSessionRelative("./a//b.txt"))
    }

    @Test
    fun `traversal and outside absolute paths are rejected`() {
        assertNull(VmPaths.mapToSessionRelative("/var/minis/../etc/passwd"))
        assertNull(VmPaths.mapToSessionRelative("../secret"))
        assertNull(VmPaths.mapToSessionRelative("a/../../b"))
        assertNull(VmPaths.mapToSessionRelative("/etc/passwd"))
        assertNull(VmPaths.mapToSessionRelative("/root/test.txt"))
        assertNull(VmPaths.mapToSessionRelative("~/test.txt"))
        assertNull(VmPaths.mapToSessionRelative(""))
    }
}
