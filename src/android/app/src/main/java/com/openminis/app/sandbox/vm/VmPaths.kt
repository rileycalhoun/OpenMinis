package com.openminis.app.sandbox.vm

/**
 * [T-code-mode-vm-migration] Maps the model-facing Linux paths the agent
 * already knows (`/var/minis/workspace/...`) onto paths relative to the
 * session directory on the VM, which is what sandboxd's file API accepts.
 *
 * This is the one deliberate compatibility shim in phase 1: prompts, skills
 * and history all speak `/var/minis/...`, and rewriting that vocabulary is a
 * later phase. Everything else about the cut is hard — there is no local
 * fallback once a server is configured.
 *
 * Rules (mirroring sandboxd's own lexical `resolve`, enforced here too so a
 * bad path fails before a network round trip):
 * - `/var/minis/<rest>` → `<rest>`; `/var/minis` itself → `""` (session root).
 * - A relative path is taken as session-relative.
 * - Any other absolute path (`/root/...`, `/etc/...`) is rejected: the VM
 *   session directory is the whole filesystem the file tools may touch.
 * - `..` components are rejected outright, never normalised — normalising
 *   is where traversal bugs live. `.` and empty components are dropped.
 */
object VmPaths {

    const val GUEST_ROOT = "/var/minis"

    /** Session-relative path, `""` for the session root, or null if invalid. */
    fun mapToSessionRelative(path: String): String? {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed.contains('\u0000')) return null
        val rest = when {
            trimmed == GUEST_ROOT || trimmed == "$GUEST_ROOT/" -> return ""
            trimmed.startsWith("$GUEST_ROOT/") -> trimmed.substring(GUEST_ROOT.length + 1)
            trimmed.startsWith("/") -> return null
            trimmed.startsWith("~") -> return null
            else -> trimmed
        }
        val components = rest.split('/')
        if (components.any { it == ".." }) return null
        return components.filter { it.isNotEmpty() && it != "." }.joinToString("/")
    }
}
