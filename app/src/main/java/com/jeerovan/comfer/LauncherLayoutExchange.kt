package com.jeerovan.comfer

import com.jeerovan.comfer.notes.canonicalNoteId
import org.json.JSONObject
import java.util.UUID

/** Encrypted staging only. None of these receipts mark a layout applied to Home. */
internal class LauncherLayoutExchange(
    private val scope: EnrollmentScope,
    private val master: ByteArray,
    private val disk: BillingRecordStore,
    private val upload: (LauncherWallpaper) -> Unit = { error("Wallpaper transfer unavailable") },
    private val release: (LauncherWallpaper) -> Unit = {},
    private val send: (JSONObject) -> JSONObject,
) {
    data class Staged(val revision: String, val home: LauncherLayout, val seeded: Boolean)

    private fun request(revision: String?) = JSONObject().put("version", 1)
        .put("generation", scope.generation).put("revision", revision ?: JSONObject.NULL)

    private fun open(revision: String, manifest: JSONObject, seeded: Boolean) =
        Staged(revision, EnrollmentCrypto.openLayout(scope, revision, manifest, master), seeded)

    private fun stage(revision: String, manifest: JSONObject, seeded: Boolean, edit: String? = null, origin: JSONObject? = null): Staged {
        val result = open(revision, manifest, seeded)
        disk.write(JSONObject().put("revision", revision).put("manifest", manifest).put("seeded", seeded).put("placementEdit", edit).put("origin", origin))
        return result
    }

    private fun exchange(body: JSONObject): JSONObject = send(body).also {
        require(it.get("version") == 1 && it.has("revision"))
    }

    private fun incoming(reply: JSONObject, fields: Int): Staged {
        val op = reply.getString("revision")
        val manifest = reply.getJSONObject("manifest")
        val result = open(op, manifest, false)
        val id = result.home.wallpaper?.id
        require(reply.length() == fields + (if (id == null) 0 else 1))
        require(if (id == null) !reply.has("wallpaperObject") else reply.get("wallpaperObject") == id)
        return result
    }

    fun join(capture: () -> LauncherLayout): Staged {
        val saved = disk.read()
        if (saved != null && saved.has("pending")) return publish(saved, retry = true)
        val cursor = saved?.getString("revision")
        if (cursor != null) require(canonicalNoteId(cursor))
        val head = exchange(request(cursor))
        if (head.has("unchanged")) {
            require(head.length() == 3 && head.get("unchanged") == true &&
                cursor != null && cursor == head.get("revision"))
            return open(cursor, saved.getJSONObject("manifest"), saved.getBoolean("seeded"))
        }
        if (!head.isNull("revision")) {
            val result = incoming(head, 3)
            return stage(result.revision, head.getJSONObject("manifest"), false)
        }
        require(head.length() == 3 && head.has("manifest"))

        // Only a complete, authenticated empty response can authorize seeding.
        require(cursor == null && head.isNull("manifest"))
        return queue(null, capture(), retry = false)
    }

    /** The activation owner passes its last applied snapshot. Never replace
     * a pending packet, or treat an incoming revision as already applied. */
    fun update(applied: Staged, authored: LauncherLayout, manualWallpaper: Boolean = false): Staged {
        val edited = authored.forPublication(applied.home, manualWallpaper)
        val saved = requireNotNull(disk.read())
        check(!saved.has("pending") && saved.getString("revision") == applied.revision)
        check(open(applied.revision, saved.getJSONObject("manifest"), saved.getBoolean("seeded")) == applied)
        if (edited == applied.home) return applied
        return queue(saved, edited, retry = true)
    }

    data class Local(val home: LauncherLayout, val imageEdit: String? = null)
    data class Change(val local: Local, val result: Staged, val appEdit: String?)

    // Keep the exact local observation through conflicts and lost replies. Room
    // advances its revision last. A second launch can finish without a network call.
    fun reconcile(revision: String, appEdit: String?, capture: (LauncherLayout) -> Local): Change? {
        val saved = requireNotNull(disk.read())
        val origin = saved.optJSONObject("origin")
        if (saved.has("pending") || saved.getString("revision") != revision) {
            if (origin == null) {
                // Before whole-Home sync, only a placement could be in flight.
                val pending = saved.optString("placementEdit").takeIf { canonicalNoteId(it) }
                check(pending != null || saved.optString("placementBase") == revision)
                val result = if (saved.has("pending")) publish(saved, retry = true)
                    else open(saved.getString("revision"), saved.getJSONObject("manifest"), false)
                return Change(Local(result.home), result, pending)
            }
            check(origin.getString("from") == revision)
            val observed = open(origin.getString("revision"), origin.getJSONObject("manifest"), false)
            val result = if (saved.has("pending")) publish(saved, retry = true)
                else open(saved.getString("revision"), saved.getJSONObject("manifest"), false)
            return Change(Local(observed.home, origin.opt("image") as? String), result, origin.opt("edit") as? String)
        }
        val manifest = saved.getJSONObject("manifest")
        val base = open(revision, manifest, saved.getBoolean("seeded"))
        val local = capture(base.home)
        val marker = JSONObject().put("from", revision).put("edit", appEdit).put("image", local.imageEdit)
        if (local.home != base.home) {
            return Change(local, queue(saved, local.home, retry = true, edit = appEdit, origin = marker), appEdit)
        }
        val head = exchange(request(revision))
        if (head.has("unchanged")) {
            require(head.length() == 3 && head.get("unchanged") == true && head.get("revision") == revision)
            return if (appEdit == null && local.imageEdit == null) null else Change(local, base, appEdit)
        }
        val next = incoming(head, 3)
        marker.put("revision", revision).put("manifest", manifest)
        return Change(local, stage(next.revision, head.getJSONObject("manifest"), false, origin = marker), appEdit)
    }

    /** Only a confirmed, already active Home can take the placement shortcut.
     * A concurrent change to other stores waits for whole-Home activation. */
    fun refreshPlacement(appliedRevision: String): Staged? {
        val saved = requireNotNull(disk.read())
        check(!saved.has("pending"))
        val revision = saved.getString("revision")
        val current = open(revision, saved.getJSONObject("manifest"), saved.getBoolean("seeded"))
        if (revision != appliedRevision) {
            // Process death after staging but before the Room commit.
            return current.takeIf { saved.opt("placementBase") == appliedRevision }
        }
        val head = exchange(request(revision))
        if (head.has("unchanged")) {
            require(head.length() == 3 && head.get("unchanged") == true && head.get("revision") == revision)
            return null
        }
        val latest = incoming(head, 3)
        if (latest.home.copy(apps = current.home.apps) != current.home) return null
        disk.write(JSONObject().put("revision", latest.revision).put("manifest", head.getJSONObject("manifest"))
            .put("seeded", false).put("placementBase", revision))
        return latest
    }

    /** Replay the original ciphertext first. The durable edit ID bridges the
     * gap between saving a signed receipt and acknowledging the Room row. */
    fun publishPlacement(edit: String, apps: LauncherAppPlacement): Staged {
        require(canonicalNoteId(edit))
        val saved = requireNotNull(disk.read())
        val current = if (saved.has("pending")) {
            check(saved.has("placementEdit"))
            publish(saved, retry = true)
        } else open(saved.getString("revision"), saved.getJSONObject("manifest"), saved.getBoolean("seeded"))
        if (saved.optString("placementEdit") == edit || current.home.apps == apps) return current
        return queue(requireNotNull(disk.read()), current.home.copy(apps = apps), retry = true, edit = edit)
    }

    private fun queue(base: JSONObject?, desired: LauncherLayout, retry: Boolean, edit: String? = null, origin: JSONObject? = null): Staged {
        val op = UUID.randomUUID().toString()
        val packet = request(base?.getString("revision")).put("operationId", op)
            .put("wallpaperObject", desired.wallpaper?.id ?: JSONObject.NULL)
            .put("manifest", EnrollmentCrypto.sealLayout(scope, op, desired, master)).toString()
        val saved = JSONObject().put("pending", packet)
        if (edit != null) saved.put("placementEdit", edit)
        if (base != null) saved.put("base", base.getJSONObject("manifest"))
        if (origin != null) saved.put("origin", origin.putOpt("revision", origin.opt("revision") ?: op)
            .putOpt("manifest", origin.opt("manifest") ?: JSONObject(packet).getJSONObject("manifest")))
        disk.write(saved)
        return publish(saved, retry)
    }

    private fun publish(saved: JSONObject, retry: Boolean): Staged {
        val request = JSONObject(saved.getString("pending"))
        val op = request.getString("operationId")
        val edit = saved.opt("placementEdit") as? String
        val origin = saved.optJSONObject("origin")
        val seed = request.isNull("revision")
        require(canonicalNoteId(op) && request.getString("generation") == scope.generation)
        val local = open(op, request.getJSONObject("manifest"), seed)
        val previous = if (seed) null else open(request.getString("revision"), saved.getJSONObject("base"), false)
        val replacement = local.home.wallpaper?.takeUnless { it == previous?.home?.wallpaper }
        if (replacement != null) upload(replacement)
        // A lost reply must retry the original operation, including its nonce and wrapped key.
        val reply = exchange(request)
        val revision = reply.getString("revision")
        if (revision == op) {
            require(reply.length() == 3 && reply.get("accepted") == op)
            return stage(op, request.getJSONObject("manifest"), seed, edit, origin).also { replacement?.let(release) }
        }
        require(reply.opt("conflict") == true || reply.opt("accepted") == op)
        val latest = incoming(reply, 4)
        val manifest = reply.getJSONObject("manifest")
        // Never replay an edit the server already accepted over a later edit.
        if (seed || reply.opt("accepted") == op) return stage(revision, manifest, false, edit, origin).also { replacement?.let(release) }

        val rebased = local.home.rebase(requireNotNull(previous).home, latest.home)
        if (rebased == latest.home) return stage(revision, manifest, false, edit, origin).also { replacement?.let(release) }
        // Bound contention. The still-pending packet can resume on the next sync.
        check(retry) { "Home changed again during sync" }
        return queue(reply, rebased, retry = false, edit = edit, origin = origin)
    }
}
