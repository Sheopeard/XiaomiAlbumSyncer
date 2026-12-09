import type {ApplicationLogEntry} from './';

export interface ApplicationLogPage {
    readonly entries: ReadonlyArray<ApplicationLogEntry>;
    readonly sources: ReadonlyArray<string>;
    readonly hasMore: boolean;
    readonly capacity: number;
}
