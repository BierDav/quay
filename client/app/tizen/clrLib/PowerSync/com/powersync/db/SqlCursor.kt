package com.powersync.db

/** The current row of a query; columns count from 0. */
interface SqlCursor {
    fun getBoolean(index: Int): Boolean?

    fun getBytes(index: Int): ByteArray?

    fun getDouble(index: Int): Double?

    fun getLong(index: Int): Long?

    fun getString(index: Int): String?
}
