/**
 * 小米登录输入；凭据只写入，不通过账号 API 返回。更新时 passToken 留空表示保持不变。
 */
export interface XiaomiAccountInput {
    readonly nickname: string;
    readonly passToken?: string | undefined;
    readonly userId: string;
}
