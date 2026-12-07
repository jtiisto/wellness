/**
 * Wellness App Shell - Tab navigation and dynamic module loading
 */
import { h, render } from 'preact';
import { signal, effect } from '@preact/signals';
import htm from 'htm';
import { Notifications } from './shared/notifications.js';
import { ToolsMenu } from './shared/tools-menu.js';
import { filterSupportedModules } from './shared/modules-filter.js';

const html = htm.bind(h);

// ==================== State ====================

const modules = signal([]);
const activeModuleId = signal(localStorage.getItem('wellness_active_module') || null);
const loading = signal(true);
const moduleComponents = signal({});
const moduleLoadErrors = signal({});

// ==================== Icons (inline SVG) ====================

const toolsOpen = signal(false);

const ICONS = {
    book: html`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" width="22" height="22">
        <path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20"/>
        <path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2z"/>
    </svg>`,
    dumbbell: html`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" width="22" height="22">
        <path d="M6.5 6.5h11M6.5 17.5h11"/>
        <rect x="2" y="4.5" width="4.5" height="15" rx="1"/>
        <rect x="17.5" y="4.5" width="4.5" height="15" rx="1"/>
        <rect x="4.5" y="7" width="2" height="10" rx="0.5"/>
        <rect x="17.5" y="7" width="2" height="10" rx="0.5"/>
    </svg>`,
    'chart-bar': html`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" width="22" height="22">
        <rect x="3" y="12" width="4" height="9" rx="1"/>
        <rect x="10" y="6" width="4" height="15" rx="1"/>
        <rect x="17" y="3" width="4" height="18" rx="1"/>
    </svg>`,
    'trending-up': html`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" width="22" height="22">
        <polyline points="3 17 9 11 13 15 21 7"/>
        <polyline points="15 7 21 7 21 13"/>
    </svg>`,
    grid: html`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" width="22" height="22">
        <rect x="3" y="3" width="7" height="7"/>
        <rect x="14" y="3" width="7" height="7"/>
        <rect x="3" y="14" width="7" height="7"/>
        <rect x="14" y="14" width="7" height="7"/>
    </svg>`,
    tools: html`<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" width="22" height="22">
        <path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z"/>
    </svg>`,
};

// ==================== Module Loading ====================

const MODULES_CACHE_KEY = 'wellness_modules_cache';

const IMPORT_MAP = {
    journal:  () => import('./journal/JournalView.js'),
    coach:    () => import('./coach/CoachView.js'),
    analysis: () => import('./analysis/AnalysisView.js'),
    trends:   () => import('./trends/TrendsView.js'),
};

const SUPPORTED_MODULE_IDS = new Set(Object.keys(IMPORT_MAP));

async function loadModules() {
    try {
        const res = await fetch('/wellness/api/modules');
        modules.value = filterSupportedModules(await res.json(), SUPPORTED_MODULE_IDS);
        localStorage.setItem(MODULES_CACHE_KEY, JSON.stringify(modules.value));
    } catch (err) {
        console.error('Failed to load modules:', err);
        // Fall back to cached modules list (offline support)
        const cached = localStorage.getItem(MODULES_CACHE_KEY);
        if (cached) {
            try {
                modules.value = filterSupportedModules(JSON.parse(cached), SUPPORTED_MODULE_IDS);
            } catch { /* corrupt cache */ }
        }
    } finally {
        if (!activeModuleId.value || !modules.value.find(m => m.id === activeModuleId.value)) {
            activeModuleId.value = modules.value[0]?.id || null;
        }
        loading.value = false;
    }
}

async function loadModuleComponent(moduleId) {
    if (moduleComponents.value[moduleId]) return;

    const loader = IMPORT_MAP[moduleId];
    if (loader) {
        try {
            const mod = await loader();
            moduleComponents.value = {
                ...moduleComponents.value,
                [moduleId]: mod.default || mod[Object.keys(mod)[0]]
            };
        } catch (err) {
            console.error(`Failed to load module ${moduleId}:`, err);
            moduleLoadErrors.value = { ...moduleLoadErrors.value, [moduleId]: err.message };
        }
    }
}

// When active module changes, load its component
effect(() => {
    if (activeModuleId.value) {
        loadModuleComponent(activeModuleId.value);
    }
});

function selectModule(id) {
    activeModuleId.value = id;
    localStorage.setItem('wellness_active_module', id);
}

// ==================== Background store init ====================

const STORE_INITIALIZERS = {
    journal:  () => import('./journal/store.js'),
    coach:    () => import('./coach/store.js'),
    analysis: () => import('./analysis/store.js'),
};

// Long enough that the active module is fully rendered and its own sync has
// settled before any background work starts. An earlier version initialized
// all stores CONCURRENTLY at boot and intermittently delayed the active
// module's first render — hence both the delay and the strictly sequential
// loop below.
const BACKGROUND_INIT_DELAY_MS = 8000;

/**
 * Start the non-active modules' stores (and so their SyncSchedulers) in the
 * background, so journal/coach data syncs regardless of which tab the user
 * opens this session — not only after a tab is first visited.
 * initializeStore() is idempotent: a view visited before (or after) this runs
 * shares the same one-shot init.
 */
function scheduleBackgroundStoreInit() {
    setTimeout(async () => {
        for (const m of modules.value) {
            if (m.id === activeModuleId.value) continue;  // its view owns init
            const load = STORE_INITIALIZERS[m.id];
            if (!load) continue;
            try {
                const store = await load();
                await store.initializeStore();  // sequential — never concurrent
            } catch (err) {
                console.error(`Background init of ${m.id} store failed:`, err);
            }
        }
    }, BACKGROUND_INIT_DELAY_MS);
}

// ==================== Components ====================

function NavBar() {
    if (modules.value.length <= 1) return null;

    return html`
        <nav class="nav-bar">
            ${modules.value.map(m => html`
                <button key=${m.id}
                    class="nav-btn ${activeModuleId.value === m.id ? 'active' : ''}"
                    onClick=${() => selectModule(m.id)}
                    style="--app-color: ${m.color}"
                    title=${m.name}
                >
                    <span class="nav-icon">${ICONS[m.icon] || ICONS.grid}</span>
                    <span class="nav-label">${m.name}</span>
                </button>
            `)}
            <button class="nav-btn tools-btn"
                onClick=${() => { toolsOpen.value = true; }}
                title="Tools"
            >
                <span class="nav-icon">${ICONS.tools}</span>
                <span class="nav-label">Tools</span>
            </button>
        </nav>
    `;
}

function ModuleContent() {
    const id = activeModuleId.value;
    const Component = moduleComponents.value[id];
    if (Component) {
        return html`<${Component} key=${id}/>`;
    }
    const error = moduleLoadErrors.value[id];
    if (error) {
        return html`<div class="loading" style="flex-direction: column; gap: 12px;">
            <p style="color: var(--text-secondary);">Failed to load module</p>
            <button class="btn-primary" onClick=${() => {
                moduleLoadErrors.value = { ...moduleLoadErrors.value, [id]: undefined };
                loadModuleComponent(id);
            }}>Retry</button>
        </div>`;
    }
    return html`<div class="loading"><div class="loading-spinner"></div></div>`;
}

function App() {
    if (loading.value) {
        return html`<div class="app"><div class="loading"><div class="loading-spinner"></div></div></div>`;
    }

    if (modules.value.length === 0) {
        return html`<div class="loading">No modules available</div>`;
    }

    return html`
        <div class="shell">
            <main class="module-content"><${ModuleContent}/></main>
            <${NavBar}/>
            <${Notifications}/>
            <${ToolsMenu} isOpen=${toolsOpen.value} onClose=${() => { toolsOpen.value = false; }}/>
        </div>
    `;
}

// ==================== Mount ====================

loadModules().then(scheduleBackgroundStoreInit);
render(html`<${App}/>`, document.getElementById('app'));
