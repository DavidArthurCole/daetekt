object Versions {

    const val DETEKT: String = "2.1.2-dae.2.5.20"
    const val SNAPSHOT_NAME: String = "main"

    fun currentOrSnapshot(): String {
        if (System.getProperty("snapshot")?.toBoolean() == true) {
            return "$SNAPSHOT_NAME-SNAPSHOT"
        }
        return DETEKT
    }
}
