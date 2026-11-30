package com.whispercpp.whisper

import android.util.Log
import java.io.File

private const val LOG_TAG = "CpuInfoProvider"

data class CpuTopology(
    val totalCores: Int,
    val efficiencyCores: Int,
    val performanceCores: Int,
    val primeCores: Int = 0
) {
    val highPerfCores: Int get() = performanceCores + primeCores
}

interface CpuInfoProvider {
    fun getAvailableProcessors(): Int
    fun getCoreFrequencies(): List<Int>
    fun getCpuTopology(): CpuTopology
    fun getCoreCapacities(): List<Int?> = emptyList()
    fun getFastCoreMask(): Long = 0L
}

open class DefaultCpuInfoProvider(
    private val sysCpuDir: File = File("/sys/devices/system/cpu"),
    private val procCpuInfo: File = File("/proc/cpuinfo")
) : CpuInfoProvider {

    override fun getAvailableProcessors(): Int =
        Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

    override fun getCoreFrequencies(): List<Int> {
        val sysfsFreqs = readFrequenciesFromSysfs()
        if (sysfsFreqs.isNotEmpty()) {
            return sysfsFreqs
        }
        return readFrequenciesFromProc()
    }

    override fun getCoreCapacities(): List<Int?> = readCapacitiesFromSysfs()

    override fun getFastCoreMask(): Long = computeFastCoreMask(getCoreCapacities())

    override fun getCpuTopology(): CpuTopology {
        val capacities = getCoreCapacities()
        if (capacities.isNotEmpty() && capacities.all { it != null && it > 0 }) {
            return computeTopologyFromCapacities(capacities.filterNotNull())
        }
        val freqs = getCoreFrequencies()
        val available = getAvailableProcessors()
        return computeTopology(available, freqs)
    }

    private fun readCapacitiesFromSysfs(): List<Int?> {
        return try {
            if (!sysCpuDir.exists() || !sysCpuDir.isDirectory) return emptyList()
            val cpuDirs = sysCpuDir.listFiles { file ->
                file.isDirectory && file.name.matches(Regex("cpu\\d+"))
            } ?: return emptyList()
            if (cpuDirs.isEmpty()) return emptyList()

            val indexedDirs = cpuDirs.mapNotNull { dir ->
                dir.name.removePrefix("cpu").toIntOrNull()?.let { it to dir }
            }.sortedBy { it.first }
            if (indexedDirs.size != cpuDirs.size) return emptyList()
            for (i in indexedDirs.indices) {
                if (indexedDirs[i].first != i) return emptyList()
            }

            var anyCapacityFile = false
            val capacities = indexedDirs.map { (_, cpuDir) ->
                val capFile = File(cpuDir, "cpu_capacity")
                if (!capFile.exists() || !capFile.canRead()) {
                    null
                } else {
                    anyCapacityFile = true
                    capFile.readText().trim().toIntOrNull()?.takeIf { it > 0 }
                }
            }
            if (anyCapacityFile) capacities else emptyList()
        } catch (e: Throwable) {
            logDebug("Couldn't read CPU capacities from sysfs", e)
            emptyList()
        }
    }

    private fun readFrequenciesFromSysfs(): List<Int> {
        return try {
            if (!sysCpuDir.exists() || !sysCpuDir.isDirectory) return emptyList()
            val cpuDirs = sysCpuDir.listFiles { file ->
                file.isDirectory && file.name.matches(Regex("cpu\\d+"))
            } ?: return emptyList()

            val sortedCpuDirs = cpuDirs.sortedBy { dir ->
                dir.name.removePrefix("cpu").toIntOrNull() ?: Int.MAX_VALUE
            }

            val frequencies = mutableListOf<Int>()
            for (cpuDir in sortedCpuDirs) {
                val maxFreqFile = File(cpuDir, "cpufreq/cpuinfo_max_freq")
                val scalingMaxFreqFile = File(cpuDir, "cpufreq/scaling_max_freq")
                val fileToRead = when {
                    maxFreqFile.canRead() -> maxFreqFile
                    scalingMaxFreqFile.canRead() -> scalingMaxFreqFile
                    else -> null
                }
                if (fileToRead != null) {
                    val freq = fileToRead.readText().trim().toIntOrNull()
                    if (freq != null && freq > 0) {
                        frequencies.add(freq)
                    }
                }
            }
            frequencies
        } catch (e: Throwable) {
            logDebug("Couldn't read CPU frequencies from sysfs", e)
            emptyList()
        }
    }

    private fun readFrequenciesFromProc(): List<Int> {
        return try {
            if (!procCpuInfo.exists() || !procCpuInfo.canRead()) return emptyList()
            val frequencies = mutableListOf<Int>()
            procCpuInfo.forEachLine { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("cpu MHz", ignoreCase = true)) {
                    val mhz = trimmed.substringAfter(":").trim().toDoubleOrNull()
                    if (mhz != null && mhz > 0.0) {
                        frequencies.add((mhz * 1000).toInt())
                    }
                }
            }
            frequencies
        } catch (e: Throwable) {
            logDebug("Couldn't read CPU frequencies from proc", e)
            emptyList()
        }
    }

    companion object {
        fun computeFastCoreMask(capacities: List<Int?>): Long {
            if (capacities.isEmpty() || capacities.size > 64) return 0L
            if (capacities.any { it == null || it <= 0 }) return 0L
            val rated = capacities.filterNotNull()
            val top = rated.maxOrNull() ?: return 0L
            val fast = rated.indices.filter { rated[it] * 2 >= top }
            if (fast.isEmpty() || fast.size == rated.size) return 0L
            return fast.fold(0L) { acc, core -> acc or (1L shl core) }
        }

        fun computeTopologyFromCapacities(capacities: List<Int>): CpuTopology {
            val top = capacities.max()
            val effCount = capacities.count { it * 2 < top }
            val fastCaps = capacities.filter { it * 2 >= top }
            val distinctFast = fastCaps.distinct().sorted()
            val primeCount: Int
            val perfCount: Int
            if (distinctFast.size >= 2 && (effCount > 0 || capacities.distinct().size >= 3)) {
                primeCount = fastCaps.count { it == distinctFast.last() }
                perfCount = fastCaps.size - primeCount
            } else {
                primeCount = 0
                perfCount = fastCaps.size
            }
            return CpuTopology(
                totalCores = capacities.size,
                efficiencyCores = effCount,
                performanceCores = perfCount,
                primeCores = primeCount
            )
        }

        fun computeTopology(availableProcessors: Int, frequencies: List<Int>): CpuTopology {
            if (frequencies.isEmpty()) {
                val available = availableProcessors.coerceAtLeast(1)
                return when {
                    available >= 8 -> CpuTopology(
                        totalCores = available,
                        efficiencyCores = 4,
                        performanceCores = available - 4,
                        primeCores = 0
                    )
                    available >= 6 -> CpuTopology(
                        totalCores = available,
                        efficiencyCores = 2,
                        performanceCores = available - 2,
                        primeCores = 0
                    )
                    else -> CpuTopology(
                        totalCores = available,
                        efficiencyCores = 0,
                        performanceCores = available,
                        primeCores = 0
                    )
                }
            }

            val total = frequencies.size
            val grouped = frequencies.groupBy { it }
            val sortedClusters = grouped.keys.sorted()

            return when (sortedClusters.size) {
                1 -> {
                    // 1 cluster = homogeneous
                    CpuTopology(
                        totalCores = total,
                        efficiencyCores = 0,
                        performanceCores = total,
                        primeCores = 0
                    )
                }
                2 -> {
                    // 2 clusters = efficiency (lower frequency) + performance (higher frequency)
                    // e.g. 2+6: 2 efficiency + 6 performance
                    val effCount = grouped[sortedClusters[0]]?.size ?: 0
                    val perfCount = grouped[sortedClusters[1]]?.size ?: 0
                    CpuTopology(
                        totalCores = total,
                        efficiencyCores = effCount,
                        performanceCores = perfCount,
                        primeCores = 0
                    )
                }
                3 -> {
                    // 3 clusters = efficiency + performance + prime
                    // e.g. 4+4+1 Tensor G3, or 4+3+1 Snapdragon
                    val effCount = grouped[sortedClusters[0]]?.size ?: 0
                    val perfCount = grouped[sortedClusters[1]]?.size ?: 0
                    val primeCount = grouped[sortedClusters[2]]?.size ?: 0
                    CpuTopology(
                        totalCores = total,
                        efficiencyCores = effCount,
                        performanceCores = perfCount,
                        primeCores = primeCount
                    )
                }
                else -> {
                    // >3 clusters: lowest is efficiency, highest is prime, middle are performance
                    val effCount = grouped[sortedClusters.first()]?.size ?: 0
                    val primeCount = grouped[sortedClusters.last()]?.size ?: 0
                    val perfCount = sortedClusters.subList(1, sortedClusters.size - 1)
                        .sumOf { grouped[it]?.size ?: 0 }
                    CpuTopology(
                        totalCores = total,
                        efficiencyCores = effCount,
                        performanceCores = perfCount,
                        primeCores = primeCount
                    )
                }
            }
        }
    }
}

private fun logDebug(msg: String, e: Throwable? = null) {
    runCatching {
        if (e != null) Log.d(LOG_TAG, msg, e) else Log.d(LOG_TAG, msg)
    }
}
