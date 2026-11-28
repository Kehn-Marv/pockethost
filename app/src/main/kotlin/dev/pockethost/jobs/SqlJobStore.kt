package dev.pockethost.jobs

import dev.pockethost.core.reliability.JobRecord
import dev.pockethost.core.reliability.JobStatus
import dev.pockethost.core.reliability.JobStore
import dev.pockethost.core.reliability.StoredJob
import dev.pockethost.data.Store

/** The durable [JobStore]: jobs live in the encrypted database and survive process death and reboots. */
class SqlJobStore(private val store: Store) : JobStore {
    override fun insertIfAbsent(job: JobRecord, payload: String?): Boolean = store.insertJobIfAbsent(job, payload)

    override fun due(now: Long, limit: Int): List<StoredJob> = store.dueJobs(now, limit).map { (r, p) -> StoredJob(r, p) }

    override fun compareAndLease(leased: JobRecord, expected: JobStatus): Boolean = store.compareAndLeaseJob(leased, expected)

    override fun update(job: JobRecord) = store.updateJob(job)

    override fun running(): List<JobRecord> = store.runningJobs()

    override fun nextAvailableAt(): Long? = store.nextJobAvailableAt()

    override fun get(id: String): StoredJob? = store.job(id)?.let { (r, p) -> StoredJob(r, p) }
}
