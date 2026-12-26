package io.dsh.localkb

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class ComposerDraft(val text:String,val image:String?,val path:String?,val name:String?,val body:String?,val count:Int)

object DraftFiles {
    fun sample(path:String,side:Int): Bitmap? {
        val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
        BitmapFactory.decodeFile(path,opts)
        opts.inJustDecodeBounds=false
        opts.inSampleSize=1
        while(maxOf(opts.outWidth,opts.outHeight)/opts.inSampleSize>side) opts.inSampleSize*=2
        return BitmapFactory.decodeFile(path,opts)
    }

    fun jpeg(context:Context,uri:Uri,file:File) {
        val temp=File.createTempFile("attachment",".tmp",context.cacheDir)
        try {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                temp.outputStream().use { input.copyTo(it) }
            }
            val bmp=requireNotNull(sample(temp.path,2048))
            try { file.outputStream().use { check(bmp.compress(Bitmap.CompressFormat.JPEG,90,it)) } }
            finally { bmp.recycle() }
        } finally { temp.delete() }
    }

    fun excerpts(context:Context,file:File,kind:String,query:String):String {
        require(kind!="unknown")
        val terms=Hybrid.tokenize(query).distinct()
        val best=java.util.PriorityQueue<Triple<Int,Int,String>>(compareBy({ it.first },{ -it.second }))
        var n=0
        Extract.forEachPage(context,file,kind) { _,page,text ->
            for(block in text.chunked(1000)) {
                val score=terms.count { block.contains(it,true) }
                best.add(Triple(score,n++,"[$page] $block"))
                if(best.size>8) best.remove()
            }
        }
        val summary=best.sortedWith(compareByDescending<Triple<Int,Int,String>> { it.first }.thenBy { it.second })
            .joinToString("\n") { it.third }
        return if(n>8) summary.padEnd(8001) else summary
    }
}

@Composable
fun thumbnail(path:String?)=produceState<Bitmap?>(null,path) {
    value=withContext(Dispatchers.IO) { path?.let { runCatching { DraftFiles.sample(it,384) }.getOrNull() } }
}.value
