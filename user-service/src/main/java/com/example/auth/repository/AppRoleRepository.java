package com.example.auth.repository;

import com.example.auth.domain.AppRole;
import com.example.auth.domain.AppRole.RoleName;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AppRoleRepository extends JpaRepository<AppRole, UUID> {
    Optional<AppRole> findByName(RoleName name);

    /** Excludes every other grant of the role and its deletion until the transaction ends. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AppRole r where r.id = :id")
    Optional<AppRole> findByIdForUpdate(@Param("id") UUID id);

    /** Excludes the deletion of the role, but not other grants, until the transaction ends. */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select r from AppRole r where r.name = :name")
    Optional<AppRole> findByNameForShare(@Param("name") RoleName name);

    List<AppRole> findAll();

    List<AppRole> findAllByIdIn(List<UUID> ids);

    List<AppRole> findAllByNameIn(List<RoleName> names);

    List<AppRole> findAllByNameNotIn(List<RoleName> names);

    List<AppRole> findAllByNameAndNameNot(RoleName name, RoleName name2);

    @Modifying(clearAutomatically = true)
    @Query(value = """
            update app_roles
               set name = coalesce(:name, name),
                   active = coalesce(:active, active),
                   updated_at = now()
             where id = :id
            """, nativeQuery = true)
    int patchRole(@Param("id") UUID id,
                  @Param("name") String name,
                  @Param("active") Boolean active);
}
