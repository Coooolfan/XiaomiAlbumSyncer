package com.coooolfan.xiaomialbumsyncer.model

import org.babyfish.jimmer.sql.Entity
import org.babyfish.jimmer.sql.GeneratedValue
import org.babyfish.jimmer.sql.GenerationType
import org.babyfish.jimmer.sql.Id

@Entity
interface OidcBinding {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long

    val issuer: String

    val subject: String

    val name: String

    val email: String?

    val username: String?

    val createdAt: Long

    val lastUsedAt: Long?
}
