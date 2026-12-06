package com.sfedu.securenotes.data.repository

import androidx.room.withTransaction
import com.sfedu.securenotes.core.database.AppDatabase

internal interface TransactionRunner {
    suspend fun <T> runInTransaction(block: suspend () -> T): T
}

internal class RoomTransactionRunner(
    private val database: AppDatabase
) : TransactionRunner {
    override suspend fun <T> runInTransaction(block: suspend () -> T): T =
        database.withTransaction { block() }
}
