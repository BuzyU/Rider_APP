package com.ridervoice.diagnostics.data.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "diag_sample",
    indices = [
        Index("localSessionId"),
        Index("createdAt")
    ]
)
data class DiagSampleEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val localSessionId: String,
    val type: String, // SELF, INBOUND, EVENT
    val payloadJson: String,
    val createdAt: Long = System.currentTimeMillis()
)
