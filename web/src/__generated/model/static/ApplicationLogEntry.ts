export interface ApplicationLogEntry {
    readonly id: number;
    readonly timestamp: number;
    readonly level: string;
    readonly source: string;
    readonly message: string;
    readonly stackTrace?: string | undefined;
}
