import test from 'node:test';
import assert from 'node:assert/strict';
import {
    PWA_SUPPORTED_MODULE_IDS,
    filterSupportedModules,
} from '../../public/js/shared/modules-filter.js';

test('filterSupportedModules: keeps compiled PWA modules in server order and drops assistant', () => {
    const serverList = [
        { id: 'journal', name: 'Journal', icon: 'book', color: '#f59e0b' },
        { id: 'coach', name: 'Coach', icon: 'dumbbell', color: '#2dd4bf' },
        { id: 'assistant', name: 'Assistant', icon: 'message-square', color: '#34d399' },
        { id: 'trends', name: 'Trends', icon: 'trending-up', color: '#38bdf8' },
    ];
    const filtered = filterSupportedModules(serverList);
    assert.deepEqual(filtered.map(m => m.id), ['journal', 'coach', 'trends']);
});

test('filterSupportedModules: accepts a Set of supported module IDs', () => {
    const raw = [
        { id: 'assistant', name: 'Assistant' },
        { id: 'coach', name: 'Coach' },
        { id: 'journal', name: 'Journal' },
    ];
    const filtered = filterSupportedModules(raw, new Set(['journal', 'coach']));
    assert.deepEqual(filtered.map(m => m.id), ['coach', 'journal']);
});

test('filterSupportedModules: handles non-arrays and malformed entries defensively', () => {
    assert.deepEqual(filterSupportedModules(null), []);
    assert.deepEqual(filterSupportedModules(undefined), []);
    assert.deepEqual(filterSupportedModules({ id: 'journal' }), []);
    assert.deepEqual(
        filterSupportedModules([null, {}, { id: 123 }, { id: 'journal', name: 'Journal' }]),
        [{ id: 'journal', name: 'Journal' }],
    );
});

test('PWA_SUPPORTED_MODULE_IDS: excludes assistant and headless modules', () => {
    assert.deepEqual(PWA_SUPPORTED_MODULE_IDS, ['journal', 'coach', 'analysis', 'trends']);
});
