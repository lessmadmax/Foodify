package com.example.foodify.ar

/** Evaluate all observations in the SAME reference-photo coordinates. No threshold relaxation. */
object ArVesselSelector {
    data class Candidate(val name:String,val frame:ArVolume.Frame?,val error:String?=null)
    fun scale(reference:ArFusion.Observation,sources:List<ArFusion.Observation>,
              food:List<List<Pair<Double,Double>>>,detection:ArVessel.Detection,
              features:List<ArVolume.V> = emptyList()):Map<String,Any?> {
        require(sources.size<=10)
        val seen=mutableSetOf<Long>()
        val usable=sources.sortedBy {if(it.id==reference.id)0 else 1}
            .filter {ArTiming.reasons(it.frame).isEmpty()&&seen.add(it.frame.depthNs)}
        val candidates=usable.map {source->
            try {Candidate("single:${source.id}",if(source.id==reference.id) reference.frame
                else ArFusion.combine(reference,listOf(source)).frame)}
            catch(e:IllegalArgumentException) {Candidate("single:${source.id}",null,e.message)}
        }.toMutableList()
        if(usable.isNotEmpty())candidates.add(try {Candidate("fused",ArFusion.combine(reference,usable).frame)}
            catch(e:IllegalArgumentException) {Candidate("fused",null,e.message)})
        if(candidates.isEmpty())throw IllegalArgumentException(
            "그릇 기준면 측정 실패 [NO_VALID_CANDIDATE]\n촬영 시각·추적 검사를 통과한 원본이 없습니다.\n"+
                sources.joinToString("\n") {"${it.id}: ${ArTiming.reasons(it.frame).joinToString(", ")}"})
        return select(candidates,food,detection,features)
    }
    internal fun select(candidates:List<Candidate>,food:List<List<Pair<Double,Double>>>,
                        detection:ArVessel.Detection,features:List<ArVolume.V> = emptyList()):Map<String,Any?> {
        require(candidates.isNotEmpty()&&candidates.size<=11)
        val valid=mutableListOf<Pair<String,Map<String,Any?>>>()
        val failures=mutableListOf<Pair<String,String>>()
        for(c in candidates)try {
            val frame=c.frame ?: throw IllegalArgumentException(c.error ?: "원본 좌표 변환을 확인해 주세요.")
            valid.add(c.name to ArVessel.scale(frame,food,detection,features))
        }catch(e:IllegalArgumentException) {failures.add(c.name to (e.message ?: "기준면 검사 실패"))}
        if(valid.isEmpty()) {
            val summaries=failures.joinToString("\n") {(name,message)->
                val code=Regex("\\[[A-Z_]+]").find(message)?.value ?: "[INVALID_DATA]"
                val counts=message.lineSequence().firstOrNull {it.startsWith("깊이 점 ")}
                val detail=if(counts!=null) counts.substringBefore('(')+" / "+
                    (Regex("현재 [^(]+").find(counts)?.value ?: "") else message.lines().drop(1).joinToString(" ").take(180)
                "$name $code: $detail"
            }
            throw IllegalArgumentException("그릇 기준면 측정 실패 [NO_VALID_CANDIDATE]\n"+
                "원본·결합 ${candidates.size}개 후보 모두 측정 기준을 통과하지 못했습니다.\n$summaries")
        }
        fun quality(value:Map<String,Any?>):List<Double> {
            val r=value["vesselReference"] as Map<*,*>
            fun n(key:String)=(r[key] as Number).toDouble()
            return listOf(n("rimInlierSectors"),n("rimInliers"),-n("rimRmseMm"),-n("rimTiltDegrees"),
                if(value["measuredHeightCm"] is Number)1.0 else 0.0,n("rimInlierSamples"))
        }
        val best=valid.maxWithOrNull(Comparator {a,b->
            val x=quality(a.second);val y=quality(b.second)
            x.indices.asSequence().map {x[it].compareTo(y[it])}.firstOrNull {it!=0} ?: 0
        })!!
        val reference=(best.second["vesselReference"] as Map<*,*>).entries.associate {it.key.toString() to it.value}+
            mapOf("measurementSelection" to "validated_candidates_v1","selectedCandidate" to best.first,
                "candidateCount" to candidates.size,"validCandidateCount" to valid.size)
        return best.second+mapOf("vesselReference" to reference)
    }
}
