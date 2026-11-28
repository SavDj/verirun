package app.verirun.repository;

import app.verirun.entity.SimulationJob;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface SimulationJobRepository extends JpaRepository<SimulationJob, UUID> {

    Optional<SimulationJob> findByJobId(String jobId);

    Optional<SimulationJob> findByJobIdAndOwner_Id(String jobId, UUID ownerId);

    boolean existsByJobIdAndOwner_Id(String jobId, UUID ownerId);

    @Modifying
    @Transactional
    @Query("UPDATE SimulationJob j SET j.status = 'RUNNING', j.startedAt = :now " +
            "WHERE j.jobId = :jobId AND j.status = 'PENDING' AND j.retryCount = :retryCount")
    int claimJob(@Param("jobId") String jobId, @Param("retryCount") int retryCount, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("UPDATE SimulationJob j SET j.status = 'COMPLETED', j.resultJson = :resultJson, j.completedAt = :now " +
            "WHERE j.jobId = :jobId AND j.status = 'RUNNING' AND j.retryCount = :retryCount")
    int completeAttempt(@Param("jobId") String jobId, @Param("retryCount") int retryCount, @Param("resultJson") String resultJson, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("UPDATE SimulationJob j SET j.status = 'FAILED', j.errorMessage = :errorMessage, j.completedAt = :now " +
            "WHERE j.jobId = :jobId AND j.status = 'RUNNING' AND j.retryCount = :retryCount")
    int failAttempt(@Param("jobId") String jobId, @Param("retryCount") int retryCount, @Param("errorMessage") String errorMessage, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("UPDATE SimulationJob j SET j.status = 'PENDING', j.retryCount = j.retryCount + 1, j.startedAt = null, j.queuedAt = :now " +
            "WHERE j.jobId = :jobId AND j.status = 'RUNNING' AND j.retryCount = :retryCount")
    int retryAttempt(@Param("jobId") String jobId, @Param("retryCount") int retryCount, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query("UPDATE SimulationJob j SET j.queuedAt = :now " +
            "WHERE j.jobId = :jobId AND j.status = 'PENDING' AND j.queuedAt <= :cutoff")
    int requeuePendingJob(@Param("jobId") String jobId, @Param("cutoff") Instant cutoff, @Param("now") Instant now);

    @Query("SELECT j.jobId FROM SimulationJob j WHERE j.status = 'PENDING' AND j.queuedAt <= :cutoff")
    List<String> findAbandonedPendingJobIds(@Param("cutoff") Instant cutoff);

    @Query("""
                SELECT j FROM SimulationJob j
                WHERE j.status = 'RUNNING'
                  AND j.startedAt IS NOT NULL
                  AND j.startedAt <= :cutoff
            """)
    List<SimulationJob> findStuckJobs(@Param("cutoff") Instant cutoff);
}
