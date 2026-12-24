export interface OidcConfigUpdateRequest {
    readonly displayName: string;
    readonly issuerUrl: string;
    readonly clientId: string;
    readonly clientSecret?: string | undefined;
    readonly scopes: string;
    readonly redirectUri: string;
}
