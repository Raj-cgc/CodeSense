package devPilot.backend.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import devPilot.backend.entity.CodeChunk;

public interface CodeChunkRepository extends JpaRepository<CodeChunk, String> {

    @Modifying
    @Transactional
    @Query("DELETE FROM CodeChunk c WHERE c.repoId = :repoId")
    void deleteByRepoId(@Param("repoId") String repoId);
}
