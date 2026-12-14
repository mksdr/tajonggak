package com.mksdr.tajonggak

import android.app.Application
import androidx.room.Room

class BellApplication : Application() {
    // The receiver can be the first component in a new process.
    internal val repository by lazy {
        val database = Room.databaseBuilder(this, BellDatabase::class.java, "bells.db")
            .addMigrations(MIGRATION_1_2)
            .build()
        BellRepository(database.bells(), BellScheduler(this))
    }
}
