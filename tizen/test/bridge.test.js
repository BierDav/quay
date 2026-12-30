// The launcher's bridge rules (tizen/launcher/bridge.js). Run: make test-tizen (node --test tizen/test/*.test.js)
'use strict';

const test = require('node:test');
const assert = require('node:assert');
const bridge = require('../launcher/bridge.js');

const APP = 'https://quay.example.org/';
const frame = {};

function event(data, overrides) {
    return Object.assign({ source: frame, origin: 'https://quay.example.org', data: data }, overrides);
}

test('origins are lower case without the default port', () => {
    assert.strictEqual(bridge.originOf('https://quay.example.org/'), 'https://quay.example.org');
    assert.strictEqual(bridge.originOf('HTTPS://Quay.Example.org:443/x'), 'https://quay.example.org');
    assert.strictEqual(bridge.originOf('http://tv.local:80?x'), 'http://tv.local');
    assert.strictEqual(bridge.originOf('https://tv.local:4443'), 'https://tv.local:4443');
    assert.strictEqual(bridge.originOf('file:///index.html'), null);
    assert.strictEqual(bridge.originOf('https://user@evil.example/'), null);
});

test('only http and https addresses are opened', () => {
    assert.ok(bridge.isOpenableUrl('https://www.youtube.com/watch?v=dQw4w9WgXcQ'));
    assert.ok(bridge.isOpenableUrl('http://example.com'));
    for (const url of [
        'javascript:alert(1)', 'file:///etc/passwd', 'tizen://x', 'data:text/html,hi', '//example.com', '/pair',
        'https://exa mple.com/', 'https://example.com/"><script>', 42, null, undefined,
        'https://example.com/' + 'a'.repeat(9000),
    ]) {
        assert.ok(!bridge.isOpenableUrl(url), String(url).slice(0, 40));
    }
});

test('the web app frame may ask to open a link, close the app, and say it is ready', () => {
    const url = 'https://www.themoviedb.org/movie/603';
    assert.deepStrictEqual(bridge.parse(event({ type: 'quay-tv', action: 'open', url: url }), APP, frame),
        { action: 'open', url: url });
    assert.deepStrictEqual(bridge.parse(event({ type: 'quay-tv', action: 'exit' }), APP, frame), { action: 'exit' });
    assert.deepStrictEqual(bridge.parse(event({ type: 'quay-tv', action: 'ready' }), APP, frame), { action: 'ready' });
});

test('messages from another origin or window are ignored', () => {
    const exit = { type: 'quay-tv', action: 'exit' };
    assert.strictEqual(bridge.parse(event(exit, { origin: 'https://evil.example' }), APP, frame), null);
    assert.strictEqual(bridge.parse(event(exit, { origin: 'http://quay.example.org' }), APP, frame), null);
    assert.strictEqual(bridge.parse(event(exit, { origin: 'null' }), APP, frame), null);
    assert.strictEqual(bridge.parse(event(exit, { source: {} }), APP, frame), null);
    assert.strictEqual(bridge.parse(event(exit), APP, null), null);
    assert.strictEqual(bridge.parse(event(exit, { source: null }), APP, null), null);
});

test('anything but a known request is ignored', () => {
    for (const data of [
        null, 'exit', { action: 'exit' }, { type: 'other', action: 'exit' }, { type: 'quay-tv', action: 'eval' },
        { type: 'quay-tv', action: 'open', url: 'javascript:alert(1)' }, { type: 'quay-tv', action: 'open' },
    ]) {
        assert.strictEqual(bridge.parse(event(data), APP, frame), null, JSON.stringify(data));
    }
});
