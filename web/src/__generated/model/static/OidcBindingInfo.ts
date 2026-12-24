export interface OidcBindingInfo {
    readonly id: number;
    readonly issuer: string;
    readonly subject: string;
    readonly name: string;
    readonly email?: string | undefined;
    readonly username?: string | undefined;
    readonly createdAt: number;
    readonly lastUsedAt?: number | undefined;
    readonly matchesCurrentIssuer: boolean;
}
