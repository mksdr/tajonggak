package com.mksdr.tajonggak

import androidx.room.Database
import androidx.room.RoomDatabase

@Database(entities = [BellEntity::class], version = 1, exportSchema = true)
internal abstract class BellDatabase : RoomDatabase() {
    abstract fun bells(): BellDao
}
