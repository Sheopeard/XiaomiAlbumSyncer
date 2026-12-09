import type {Executor} from '../';
import type {ApplicationLogPage} from '../model/static/';

export class LogController {

    constructor(private executor: Executor) {}

    readonly list: (options: LogControllerOptions['list']) => Promise<
        ApplicationLogPage
    > = async(options) => {
        let _uri = '/api/logs';
        let _separator = _uri.indexOf('?') === -1 ? '?' : '&';
        let _value: any = undefined;
        _value = options.level;
        if (_value !== undefined && _value !== null) {
            _uri += _separator
            _uri += 'level='
            _uri += encodeURIComponent(_value);
            _separator = '&';
        }
        _value = options.source;
        if (_value !== undefined && _value !== null) {
            _uri += _separator
            _uri += 'source='
            _uri += encodeURIComponent(_value);
            _separator = '&';
        }
        _value = options.q;
        if (_value !== undefined && _value !== null) {
            _uri += _separator
            _uri += 'q='
            _uri += encodeURIComponent(_value);
            _separator = '&';
        }
        _value = options.limit;
        if (_value !== undefined && _value !== null) {
            _uri += _separator
            _uri += 'limit='
            _uri += encodeURIComponent(_value);
            _separator = '&';
        }
        return (await this.executor({uri: _uri, method: 'GET'})) as Promise<ApplicationLogPage>;
    }
}

export type LogControllerOptions = {
    'list': {
        readonly level?: string | undefined,
        readonly source?: string | undefined,
        readonly q?: string | undefined,
        readonly limit?: number | undefined
    }
}
