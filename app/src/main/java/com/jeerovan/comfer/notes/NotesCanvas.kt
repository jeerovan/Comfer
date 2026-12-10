package com.jeerovan.comfer.notes

import androidx.compose.ui.platform.LocalResources
import com.jeerovan.comfer.R
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextDecoration

/** Task lines coexist with prose; the plain-text markers also survive copy and backup. */
internal data class InlineCheck(val start:Int,val end:Int,val checked:Boolean,val label:String)
internal fun inlineChecks(text:String):List<InlineCheck> = Regex("(?m)^\\[([ xX])\\] (.*)$").findAll(text).filter{it.range.first>text.indexOf('\n')&&text.contains('\n')}.map{
    InlineCheck(it.range.first,it.range.last+1,it.groupValues[1]!=" ",it.groupValues[2])
}.toList()

@Composable internal fun NotesCanvas(model:NotesViewModel,modifier:Modifier=Modifier) {
    val resources=LocalResources.current
    fun text()=model.title+if(model.body.text.isNotEmpty())"\n"+model.body.text else ""
    var value by remember(model.draft?.id){mutableStateOf(TextFieldValue(text()))}
    var commandSeen by remember(model.draft?.id){mutableIntStateOf(model.canvasCommand?.sequence?:0)}
    var preview by remember{mutableStateOf<NoteImage?>(null)}
    var activeSegment by remember(model.draft?.id){mutableIntStateOf(0)}
    val focuses=remember(model.draft?.id){mutableMapOf<String,FocusRequester>()}
    fun update(next:TextFieldValue,listEdit:Boolean=false){
        if (next.text === value.text) {
            value=next;model.selectCanvas(next.selection);return
        }
        val continued=if(next.text.length==value.text.length+1)NoteFormatting.continueList(value.text,next.text)else null
        val updated=continued?.let{TextFieldValue(it.first,TextRange(it.second))}?:next
        value=updated;model.updateCanvas(updated,listEdit,activeSegment)
    }
    fun toggle(start:Int){if(start+2<value.text.length){val c=if(value.text[start+1]==' ')"x" else " ";update(value.copy(text=value.text.replaceRange(start+1,start+2,c)))}}
    LaunchedEffect(model.title,model.body.text){if(value.text.length!=model.title.length+model.body.text.length+(if(model.body.text.isEmpty())0 else 1) ||
        !value.text.startsWith(model.title) || (model.body.text.isNotEmpty() && (value.text.getOrNull(model.title.length)!='\n' ||
        !value.text.regionMatches(model.title.length+1,model.body.text,0,model.body.text.length)))){val next=text();value=TextFieldValue(next,TextRange(value.selection.start.coerceAtMost(next.length)))}}
    LaunchedEffect(model.findTarget,model.findSelection){val offset=when(model.findTarget){"title"->0;"body"->model.title.length+1;else->return@LaunchedEffect};value=value.copy(selection=TextRange((offset+model.findSelection.start).coerceAtMost(value.text.length),(offset+model.findSelection.end).coerceAtMost(value.text.length)))}
    LaunchedEffect(model.canvasCommand){model.canvasCommand?.let{command->if(commandSeen!=command.sequence){
        commandSeen=command.sequence
        if(command.kind=="url"){
            val start=value.selection.min;val end=value.selection.max
            val label=command.text.ifBlank{command.value}
            val updated=value.text.replaceRange(start,end,label)
            val sameText=updated==value.text
            update(TextFieldValue(updated,TextRange(start+label.length)))
            model.link(start,start+label.length,command.value,recordUndo=sameText)
        }else{
            val next=NoteFormatting.list(value.text,value.selection.min,value.selection.max,command.kind)
            update(TextFieldValue(next.first,TextRange(next.second)),listEdit=true)
        }
        focuses[model.images.getOrNull(activeSegment-1)?.id?:"note-text"]?.requestFocus()
    }}}
    // Once opened, keep the same input connection when a long edit shrinks.
    var large by remember(model.draft?.id){mutableStateOf(value.text.length>LARGE_CANVAS_THRESHOLD)}
    if (value.text.length>LARGE_CANVAS_THRESHOLD && !large) SideEffect { large=true }
    if (large) {
        LargeNoteCanvas(model,value,modifier,{ next ->
            activeSegment=model.images.count { (it.offset ?: Int.MAX_VALUE)<next.selection.start }
            update(next)
        },{ preview=it })
        preview?.let { NotePhotoPreview(it,model){preview=null} }
        return
    }
    // Observe formatting in composition so toolbar-only edits invalidate text layout immediately.
    val marks=model.marks
    val heading=MaterialTheme.typography.headlineMedium
    val body=MaterialTheme.typography.bodyLarge
    val subheadingStyle=MaterialTheme.typography.headlineSmall
    val smallHeadingStyle=MaterialTheme.typography.titleMedium
    val linkColor=MaterialTheme.colorScheme.primary
    val surfaceColor=MaterialTheme.colorScheme.surface
    val checks=remember(value.text){inlineChecks(value.text)}
    val latestChecks by rememberUpdatedState(checks)
    val toggleCurrent by rememberUpdatedState<(Int)->Unit>(::toggle)
    BoxWithConstraints(modifier){
        val minHeight=maxHeight
        LazyColumn(Modifier.fillMaxSize().testTag("notes-canvas")) {
            items(model.images.size+1,key={index->model.images.getOrNull(index-1)?.id?:"note-text"}) { segment ->
            val previous=model.images.getOrNull(segment-1)
            val start=(previous?.offset?:0).coerceIn(0,value.text.length)
            val end=(model.images.getOrNull(segment)?.offset?:value.text.length).coerceIn(start,value.text.length)
            val key=previous?.id?:"note-text"
            val focus=remember(key){focuses.getOrPut(key){FocusRequester()}}
            var layout by remember(key){mutableStateOf<TextLayoutResult?>(null)}
            val renderedText=value.text
            val localValue=TextFieldValue(value.text.substring(start,end),TextRange((value.selection.start-start).coerceIn(0,end-start),(value.selection.end-start).coerceIn(0,end-start)),
                value.composition?.takeIf{it.min>=start&&it.max<=end}?.let{TextRange(it.start-start,it.end-start)})
            Column {
            previous?.let{image->NoteImageView(image,Modifier.fillMaxWidth().padding(vertical=8.dp).clickable{preview=image})}
            BasicTextField(localValue,onChange@{next->
                activeSegment=segment
                // Keep an image on its own paragraph, including when all preceding text is erased.
                val replacement=if(segment<model.images.size&&!next.text.endsWith("\n\n"))next.text.trimEnd('\n')+"\n\n" else next.text
                // IME callbacks can arrive before recomposition after undo/replacement.
                val currentStart=(model.images.getOrNull(segment-1)?.offset?:0).coerceIn(0,value.text.length)
                val currentEnd=(model.images.getOrNull(segment)?.offset?:value.text.length).coerceIn(currentStart,value.text.length)
                if(next.text==localValue.text&&next.text!=value.text.substring(currentStart,currentEnd))return@onChange
                update(TextFieldValue(value.text.replaceRange(currentStart,currentEnd,replacement),TextRange(currentStart+next.selection.start,currentStart+next.selection.end),next.composition?.let{TextRange(currentStart+it.start,currentStart+it.end)}))
            },Modifier.fillMaxWidth().heightIn(min=if(model.images.isEmpty())minHeight else if(segment==model.images.size)120.dp else 48.dp).focusRequester(focus)
                .onFocusChanged{if(it.isFocused)activeSegment=segment}
                .testTag(if(segment==0)"notes-editor" else "notes-editor-after-image-${segment}")
                .semantics{customActions=checks.filter{it.start>=start&&it.start<end}.mapIndexed{index,item->CustomAccessibilityAction(resources.getString(if(item.checked)R.string.module_uncheck_item_1_d_2_s else R.string.module_check_item_1_d_2_s,index+1,item.label)){toggle(item.start);true}}}
                .pointerInput(start,end){awaitEachGesture{
                    val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                    val result=layout ?: return@awaitEachGesture
                    val index=start+result.getOffsetForPosition(down.position)
                    val check=latestChecks.firstOrNull{index in it.start..it.start+3} ?: return@awaitEachGesture
                    val bounds=result.getBoundingBox(check.start-start)
                    if(down.position.y<bounds.top||down.position.y>bounds.bottom||down.position.x>result.getBoundingBox(check.start+3-start).right)return@awaitEachGesture
                    down.consume()
                    val up=waitForUpOrCancellation(pass=PointerEventPass.Initial)
                    if(up!=null){up.consume();toggleCurrent(check.start)}
                }},
                textStyle=body.copy(color=MaterialTheme.colorScheme.onSurface,lineHeight=androidx.compose.ui.unit.TextUnit.Unspecified),cursorBrush=SolidColor(MaterialTheme.colorScheme.primary),
                onTextLayout={layout=it},visualTransformation=VisualTransformation{_->
                    val input=AnnotatedString(renderedText)
                    val found=inlineChecks(input.text)
                    val display=StringBuilder(input.text);found.forEach{display.replace(it.start,it.start+4,if(it.checked)"●   " else "○   ")}
                    val titleEnd=input.text.indexOf('\n').let{if(it<0)input.length else it}
                    TransformedText(buildAnnotatedString{
                        append(display.toString());addStyle(heading.toSpanStyle(),0,titleEnd)
                        marks.sortedBy{if(it.kind=="paragraph")0 else 1}.forEach{mark->
                            val style=when(mark.kind){
                                "paragraph"->when(mark.value){"title"->heading.toSpanStyle();"heading"->subheadingStyle.toSpanStyle();"subheading"->smallHeadingStyle.toSpanStyle();else->body.toSpanStyle()}
                                "bold"->SpanStyle(fontWeight=FontWeight.Bold)
                                "italic"->SpanStyle(fontStyle=FontStyle.Italic)
                                "underline"->SpanStyle(textDecoration=TextDecoration.Underline)
                                "strike"->SpanStyle(textDecoration=TextDecoration.LineThrough)
                                "color"->SpanStyle(color=noteTextColor(mark.value,surfaceColor))
                                "url"->SpanStyle(color=linkColor,textDecoration=TextDecoration.Underline)
                                else->SpanStyle()
                            }
                            if(mark.start<input.length)addStyle(style,mark.start,mark.end.coerceAtMost(input.length))
                        }
                        val strikes=marks.filter{it.kind=="strike"}+found.filter{it.checked}.map{NoteMark(it.start+4,it.end,"strike")}
                        strikes.forEach{if(it.start<input.length)addStyle(SpanStyle(textDecoration=TextDecoration.LineThrough),it.start,it.end.coerceAtMost(input.length))}
                        marks.filter{it.kind=="underline"||it.kind=="url"}.forEach{under->strikes.forEach{strike->
                            val from=maxOf(under.start,strike.start);val to=minOf(under.end,strike.end,input.length)
                            if(to>from)addStyle(SpanStyle(textDecoration=TextDecoration.Underline+TextDecoration.LineThrough),from,to)
                        }}
                    }.subSequence(start,end),OffsetMapping.Identity)
                },decorationBox={inner->Box{if(segment==0&&value.text.isEmpty())Text(resources.getString(R.string.ui_title),style=heading,color=MaterialTheme.colorScheme.onSurfaceVariant);inner()}})
            }
            }

        }
    }
    preview?.let { NotePhotoPreview(it,model){preview=null} }
}

@Composable private fun NotePhotoPreview(image:NoteImage,model:NotesViewModel,dismiss:()->Unit){
    val resources=LocalResources.current
    AlertDialog(onDismissRequest=dismiss,text={NoteImageView(image,Modifier.fillMaxWidth())},
        confirmButton={NotesIconButton(onClick={model.removeImage(image.id);dismiss()}){Icon(Icons.Outlined.Delete,resources.getString(R.string.module_remove_image))}},
        dismissButton={NotesIconButton(onClick=dismiss){Icon(Icons.Outlined.Close,resources.getString(R.string.module_close_image))}})
}

@Composable internal fun NoteImageView(image:NoteImage,modifier:Modifier=Modifier) {
    val resources=LocalResources.current
    val result by produceState<Pair<android.graphics.Bitmap?,Boolean>>(null to true,image.id,image.jpeg){value=withContext(Dispatchers.Default){NotesImages.decode(image)} to false}
    result.first?.let{Image(it.asImageBitmap(),resources.getString(R.string.module_note_image),modifier.aspectRatio(image.width.toFloat()/image.height),contentScale=ContentScale.Fit)}
        ?:Text(if(result.second)resources.getString(R.string.module_loading_image) else resources.getString(R.string.module_image_unavailable),modifier)
}
/** Persist color names, not theme-specific RGB values. Match the active surface, including dynamic themes. */
internal fun noteTextColor(value:String,surface:Color=Color.White):Color =
    if(surface.luminance()<.5f) when(value){
        "red"->Color(0xFFFF9C99);"orange"->Color(0xFFF3C06B);"green"->Color(0xFF85D69F);"blue"->Color(0xFF9DC4FF);"purple"->Color(0xFFD3B0FF);else->Color.Unspecified
    } else when(value){
        "red"->Color(0xFF902323);"orange"->Color(0xFF6A4700);"green"->Color(0xFF205A34);"blue"->Color(0xFF234C82);"purple"->Color(0xFF653780);else->Color.Unspecified
    }
