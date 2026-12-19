package xyz.mdhv.asom.mesh.testkit

/**
 * The presence of this class on the class path is half of the test-only loopback switch (the other half is `-Dasom.mesh.testLoopback=true`).
 * It lives in `testFixtures`, so it is absent from every shipped jar (`ShippedJarHasNoTestkit`). Never reference it from main.
 */
object TestOnlySentinel {
    const val LABEL = "asom mesh TEST-ONLY kit: loopback and frame taps are allowed only here"
}
