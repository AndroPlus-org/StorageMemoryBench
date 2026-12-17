package jp.androplus.bench

object NativeBench {
    init {
        System.loadLibrary("bench")
    }

    const val MEM_READ = 0
    const val MEM_WRITE = 1
    const val MEM_COPY = 2

    /** Bytes/s. Creates (truncates) the file. */
    @JvmStatic external fun seqWrite(path: String, size: Long, block: Int): Double

    /** Bytes/s. */
    @JvmStatic external fun seqRead(path: String, size: Long, block: Int): Double

    /** IOPS. One thread per file; each file must already hold [size] bytes. */
    @JvmStatic external fun randomIo(paths: Array<String>, size: Long, block: Int, write: Boolean, millis: Int): Double

    /** Bytes/s summed over all threads. */
    @JvmStatic external fun memBandwidth(mode: Int, bytes: Long, threads: Int): Double

    /** Nanoseconds per dependent load. */
    @JvmStatic external fun memLatency(bytes: Long, loads: Long, cpu: Int): Double

    @JvmStatic external fun fastestCpu(): Int
}
