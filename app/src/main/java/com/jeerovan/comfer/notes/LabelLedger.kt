package com.jeerovan.comfer.notes

import org.json.JSONArray
import org.json.JSONObject

/** Content edits never own labels. Metadata and each membership have their own
 * authored clock. A deleted identity cannot be reused by a stale editor. */
internal class LabelLedger(private val dao:NotesDao,private val cipher:NotesCipher) {
    private fun identity(key:String)="Comfer Notes label action 1:$key"
    private fun decode(row:NoteLabelAction)=JSONObject(cipher.open(row.payload,identity(row.key),false).decodeToString())
    suspend fun read(key:String)=dao.labelAction(key)?.let(::decode)
    suspend fun put(key:String,value:JSONObject,dirty:Boolean=false) {
        val bytes=value.toString().toByteArray()
        try { dao.putLabelAction(NoteLabelAction(key,cipher.seal(bytes,identity(key),false),dirty)) }
        finally { bytes.fill(0) }
    }
    private fun stamp(label:String,edit:NoteEdit)=JSONObject().put("label",label).put("utcMicros",edit.utcMicros).put("id",edit.id)
    private fun edit(value:JSONObject)=NoteEdit(value.getLong("utcMicros"),value.getString("id"))
    private fun key(value:JSONObject):String {
        val id=value.getString("label")
        require(canonicalNoteId(id))
        if(!value.has("item")) return "label:$id"
        val item=value.getString("item")
        require(canonicalNoteId(item))
        return "link:$id:$item"
    }
    suspend fun definition(label:NoteLabel,deleted:Boolean=false,initial:Boolean=false) {
        if(label.id==Note.INBOX) return
        val old=read("label:"+label.id)
        if(initial && old!=null) return
        require(old==null || !old.isNull("name")) { "Label was deleted" }
        val edit=NoteEdit.now()
        val value=stamp(label.id,if(initial) edit.copy(utcMicros=0) else edit)
            .put("name",if(deleted) JSONObject.NULL else label.name).put("tag",label.tag)
        put(key(value),value,true)
        if(deleted) dao.forgetLabelLinks(label.id)
    }
    private fun memberships(note:Note)=if(note.notebook==Note.INBOX) note.tags else note.tags+note.notebook
    suspend fun change(old:Note?,note:Note,initial:Boolean=false) {
        val before=old?.let(::memberships).orEmpty()
        val after=memberships(note)
        for(id in (before-after)+(after-before)) {
            val k="link:$id:${note.id}"
            if(initial && dao.labelAction(k)!=null) continue
            val edit=NoteEdit.now()
            put(k,stamp(id,if(initial) edit.copy(utcMicros=0) else edit)
                .put("item",note.id).put("assigned",id in after),true)
        }
    }
    suspend fun remap(old:String,next:String) {
        for(row in dao.labelActionsFor(old)) {
            val changed=decode(row).put("item",next)
            put(key(changed),changed,true)
            dao.forgetLabelAction(row.key)
        }
    }
    suspend fun pending(scope:String):JSONArray {
        val batch=JSONArray()
        var bytes=0
        for(row in dao.dirtyLabels()) {
            val entry=decode(row)
            if(entry.has("item") && (dao.syncHead(scope,entry.getString("item"))?.cloudRevision ?: 0L)<=0L) continue
            bytes+=entry.toString().toByteArray().size+1
            if(bytes>240*1024) { require(batch.length()>0);break }
            batch.put(entry)
            if(batch.length()==64) break
        }
        return batch
    }
    suspend fun accepted(changes:JSONArray) {
        for(i in 0 until changes.length()) {
            val entry=changes.getJSONObject(i)
            val k=key(entry)
            val row=dao.labelAction(k) ?: continue
            if(edit(decode(row))==edit(entry)) dao.putLabelAction(row.copy(dirty=false))
        }
    }
    suspend fun receive(value:JSONObject):Boolean {
        val k=key(value)
        val old=read(k)
        val edit=edit(value)
        require(value.length()==5)
        if(value.has("item")) {
            require(value.get("assigned") is Boolean)
            val label=requireNotNull(read("label:"+value.getString("label")))
            if(label.isNull("name")) return false
        } else {
            require(value.get("tag") is Boolean && value.has("name"))
            if(!value.isNull("name")) require(value.get("name") is String && value.getString("name").isNotBlank())
            if(old!=null) {
                require(old.getBoolean("tag")==value.getBoolean("tag"))
                if(old.isNull("name")) return false
            }
            if(value.isNull("name")) {
                dao.forgetLabelLinks(value.getString("label"))
                put(k,value)
                return true
            }
        }
        if(old!=null && !edit.isLaterThan(edit(old))) return false
        put(k,value)
        return true
    }
    suspend fun project(note:Note,labels:Map<String,NoteLabel>):Note {
        val tags=note.tags.filterTo(mutableSetOf()){labels[it]?.tag==true}
        var book=note.notebook.takeIf { labels[it]?.tag==false } ?: Note.INBOX
        for(row in dao.labelActionsFor(note.id)) {
            val action=decode(row)
            val label=labels[action.getString("label")] ?: continue
            val on=action.getBoolean("assigned")
            if(label.tag) {
                if(on) tags.add(label.id) else tags.remove(label.id)
            } else if(on) book=label.id else if(book==label.id) book=Note.INBOX
        }
        return note.copy(tags=tags,notebook=book)
    }
}
