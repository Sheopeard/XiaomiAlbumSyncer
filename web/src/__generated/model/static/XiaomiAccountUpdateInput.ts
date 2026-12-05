/**
 * 更新本地昵称。提供新凭据时才更新小米账号的登录信息。
 */
export interface XiaomiAccountUpdateInput {
    readonly nickname: string;
    readonly passToken?: string;
    readonly userId?: string;
}
