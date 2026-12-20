package com.coooolfan.xiaomialbumsyncer.model

import org.babyfish.jimmer.sql.Entity
import org.babyfish.jimmer.sql.GeneratedValue
import org.babyfish.jimmer.sql.GenerationType
import org.babyfish.jimmer.sql.Id

@Entity
interface SystemConfig {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long

    val password: String

    val exifToolPath: String

    val assetsDateMapTimeZone: String

    val notifyConfig: NotifyConfig

    val starNoticeDismissed: Boolean

    val passwordLoginEnabled: Boolean

    val passkeyLoginEnabled: Boolean

    val oidcLoginEnabled: Boolean

    val oidcConfig: OidcConfig
}
