package org.pmis.modules.mrt

import kotlin.math.exp

/**
 * Pure-Kotlin evaluator for the offline trained Gradient Boosted Decision Tree (GBDT)
 * MRT IMU stop/dwell classifier (`imu_stop_gbdt_v1.json`).
 *
 * Zero native/TFLite/external dependencies so `:modules:mrt` runs identically in JVM tests and Android.
 */
class ImuStopMlModel(
    val modelVersion: String,
    val featureNames: List<String>,
    val initLogit: Double,
    val learningRate: Double,
    val enterProb: Double,
    val exitProb: Double,
    val minDwellSeconds: Int,
    val mergeGapSeconds: Int,
    private val trees: List<Tree>
) {
    class Tree(
        val feature: IntArray,
        val threshold: DoubleArray,
        val left: IntArray,
        val right: IntArray,
        val value: DoubleArray
    ) {
        fun predict(features: DoubleArray): Double {
            var node = 0
            while (true) {
                val fIdx = feature[node]
                if (fIdx < 0) return value[node]
                node = if (features[fIdx] <= threshold[node]) left[node] else right[node]
            }
        }
    }

    fun predictStopProbability(features: DoubleArray): Double {
        var logit = initLogit
        for (i in trees.indices) {
            logit += learningRate * trees[i].predict(features)
        }
        return if (logit >= 0.0) {
            val z = exp(-logit)
            1.0 / (1.0 + z)
        } else {
            val z = exp(logit)
            z / (1.0 + z)
        }
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun fromJson(jsonText: String): ImuStopMlModel {
            val root = MiniJsonParser(jsonText).parseValue() as Map<String, Any?>
            val modelVersion = root["model_version"] as? String ?: "imu_ml_gbdt_v1.0.0"
            val featureNames = (root["feature_names"] as List<Any?>).map { it.toString() }
            val initLogit = (root["init_logit"] as Number).toDouble()
            val lr = (root["learning_rate"] as Number).toDouble()
            val enterProb = (root["enter_prob"] as? Number)?.toDouble() ?: 0.58
            val exitProb = (root["exit_prob"] as? Number)?.toDouble() ?: 0.38
            val minDwell = (root["min_dwell_s"] as? Number)?.toInt() ?: 10
            val mergeGap = (root["merge_gap_s"] as? Number)?.toInt() ?: 28

            val rawTrees = root["trees"] as List<Map<String, Any?>>
            val trees = rawTrees.map { t ->
                val fList = t["feature"] as List<Number>
                val thList = t["threshold"] as List<Number>
                val lList = t["left"] as List<Number>
                val rList = t["right"] as List<Number>
                val vList = t["value"] as List<Number>
                Tree(
                    feature = IntArray(fList.size) { fList[it].toInt() },
                    threshold = DoubleArray(thList.size) { thList[it].toDouble() },
                    left = IntArray(lList.size) { lList[it].toInt() },
                    right = IntArray(rList.size) { rList[it].toInt() },
                    value = DoubleArray(vList.size) { vList[it].toDouble() }
                )
            }
            return ImuStopMlModel(
                modelVersion = modelVersion,
                featureNames = featureNames,
                initLogit = initLogit,
                learningRate = lr,
                enterProb = enterProb,
                exitProb = exitProb,
                minDwellSeconds = minDwell,
                mergeGapSeconds = mergeGap,
                trees = trees
            )
        }
    }
}

private class MiniJsonParser(private val s: String) {
    private var i = 0

    fun parseValue(): Any? {
        skipWs()
        if (i >= s.length) throw IllegalArgumentException("Unexpected EOF in JSON")
        return when (val c = s[i]) {
            '{' -> parseObject()
            '[' -> parseArray()
            '"' -> parseString()
            't' -> { i += 4; true }
            'f' -> { i += 5; false }
            'n' -> { i += 4; null }
            '-', in '0'..'9' -> parseNumber()
            else -> throw IllegalArgumentException("Unexpected char '$c' at $i")
        }
    }

    private fun skipWs() {
        while (i < s.length && s[i].isWhitespace()) i++
    }

    private fun parseObject(): Map<String, Any?> {
        i++ // {
        val map = LinkedHashMap<String, Any?>()
        skipWs()
        if (i < s.length && s[i] == '}') {
            i++
            return map
        }
        while (i < s.length) {
            skipWs()
            val key = parseString()
            skipWs()
            if (i < s.length && s[i] == ':') i++
            val value = parseValue()
            map[key] = value
            skipWs()
            if (i < s.length && s[i] == ',') {
                i++
                continue
            }
            if (i < s.length && s[i] == '}') {
                i++
                return map
            }
            throw IllegalArgumentException("Malformed object at $i")
        }
        return map
    }

    private fun parseArray(): List<Any?> {
        i++ // [
        val list = ArrayList<Any?>()
        skipWs()
        if (i < s.length && s[i] == ']') {
            i++
            return list
        }
        while (i < s.length) {
            list.add(parseValue())
            skipWs()
            if (i < s.length && s[i] == ',') {
                i++
                continue
            }
            if (i < s.length && s[i] == ']') {
                i++
                return list
            }
            throw IllegalArgumentException("Malformed array at $i")
        }
        return list
    }

    private fun parseString(): String {
        i++ // "
        val sb = StringBuilder()
        while (i < s.length) {
            val c = s[i++]
            if (c == '"') return sb.toString()
            if (c == '\\' && i < s.length) {
                when (val esc = s[i++]) {
                    '"', '\\', '/' -> sb.append(esc)
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        val hex = s.substring(i, minOf(i + 4, s.length))
                        sb.append(hex.toInt(16).toChar())
                        i += 4
                    }
                    else -> sb.append(esc)
                }
            } else {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun parseNumber(): Number {
        val start = i
        var isFloat = false
        while (i < s.length) {
            val c = s[i]
            if (c in '0'..'9' || c == '-' || c == '+') {
                i++
            } else if (c == '.' || c == 'e' || c == 'E') {
                isFloat = true
                i++
            } else {
                break
            }
        }
        val token = s.substring(start, i)
        return if (isFloat) token.toDouble() else token.toLong()
    }
}
