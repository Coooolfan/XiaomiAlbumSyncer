package com.coooolfan.xiaomialbumsyncer.model

import org.babyfish.jimmer.sql.Entity
import org.babyfish.jimmer.sql.Id

@Entity
interface OidcState {
    @Id
    val id: String

    val flow: String

    val nonce: String

    val codeVerifier: String

    val redirectUri: String

    val bindingName: String?

    val sessionTokenHash: String?

    val createdAt: Long

    val expiresAt: Long
}
