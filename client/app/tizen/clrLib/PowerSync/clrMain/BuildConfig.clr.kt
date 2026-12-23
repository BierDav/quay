@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
internal actual object BuildConfig {
    /** Whether PowerSync logs everything instead of only warnings. */
    actual val isDebug: Boolean = System.Environment.GetEnvironmentVariable("POWERSYNC_DEBUG") == "true"
}
