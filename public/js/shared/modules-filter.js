/**
 * Pure module-discovery filter for the PWA shell.
 *
 * Filters server or cached `/api/modules` lists down to modules that have a
 * compiled view in the PWA's `importMap`, preserving server order and
 * discarding unknown or malformed entries before active-tab selection or
 * background store initialization runs.
 */

export const PWA_SUPPORTED_MODULE_IDS = ['journal', 'coach', 'analysis', 'trends'];

export function filterSupportedModules(rawModules, supportedIds = PWA_SUPPORTED_MODULE_IDS) {
    if (!Array.isArray(rawModules)) return [];
    const allowed = supportedIds instanceof Set ? supportedIds : new Set(supportedIds);
    return rawModules.filter(m => m && typeof m.id === 'string' && allowed.has(m.id));
}
