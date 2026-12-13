package com.example.foodify.ar

import java.io.File

/** Reuse only derived image geometry for the last set of saved frames. */
internal class ArFoodGeometry private constructor(private val frames:List<File>) {
    private val tracks by lazy {runCatching {ArMultiview.buildTracks(frames)}}
    private val projected=mutableMapOf<String,Result<ArMultiview.Result>>()
    private val contours=ArContourRim.Cache()

    @Synchronized fun reconstruct(reference:File):ArMultiview.Result =
        projected.getOrPut(reference.name) {runCatching {tracks.getOrThrow().project(reference.name)}}.getOrThrow()

    @Synchronized fun anchor(reference:File):List<Pair<Double,Double>>? =
        ArContourRim.anchor(reference,contours)

    @Synchronized fun rim(reference:File,start:List<Pair<Double,Double>>,food:List<List<Pair<Double,Double>>>) =
        ArContourRim.reconstructFood(reference,frames,start,food,contours)

    companion object {
        private data class Input(val path:String,val size:Long,val modified:Long)
        private var last:Pair<List<Input>,ArFoodGeometry>?=null

        @Synchronized fun forFrames(frames:List<File>):ArFoodGeometry {
            val input=frames.flatMap {folder->
                listOf("metadata.json","camera-y.u8").map {name->
                    val file=File(folder,name)
                    Input(file.canonicalPath,file.length(),file.lastModified())
                }
            }
            return last?.takeIf {it.first==input}?.second
                ?: ArFoodGeometry(frames.toList()).also {last=input to it}
        }
    }
}
