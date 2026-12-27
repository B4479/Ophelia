package io.dsh.localkb

/** Unload only already-initialized JNI engines, always from an IO dispatcher.
 * Each engine serializes release against any in-flight generation.
 */
object ModelMemory {
    @Volatile var chatLoaded=false
    @Volatile var visionLoaded=false

    fun release(type:String?=null) {
        if(chatLoaded && (type==null || type==Catalog.TYPE_CHAT)) LocalLlm.unload()
        if(visionLoaded && (type==null || type==Catalog.TYPE_VISION)) LocalVision.unload()
    }
}
