package xyz.mdhv.asom.loadgen

import kotlin.system.exitProcess

/** Main class of the `asom-loadgen` launcher. */
fun main(args: Array<String>) {
    exitProcess(Cli(LoadgenEnv.system()).run(args.toList()))
}
