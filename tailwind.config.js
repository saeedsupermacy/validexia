/** @type {import('tailwindcss').Config} */
export default {
  content: [
    "./index.html",
    "./src/**/*.{js,ts,jsx,tsx}",
  ],
  darkMode: 'class',
  theme: {
    extend: {
      colors: {
        base: 'rgb(var(--bg-base-rgb) / <alpha-value>)',
        sidebar: 'var(--bg-sidebar)',
        surface: 'rgb(var(--bg-surface-rgb) / <alpha-value>)',
        'surface-hover': 'rgb(var(--bg-hover-rgb) / <alpha-value>)',
        elevated: 'var(--bg-elevated)',
        interactive: 'var(--bg-interactive)',
        selected: 'var(--bg-selected)',
        overlay: 'var(--bg-overlay)',
        inverse: 'var(--bg-inverse)',

        accent: {
          DEFAULT: 'rgb(var(--accent-rgb) / <alpha-value>)',
          hover: 'var(--accent-hover)',
          muted: 'var(--accent-muted)',
          solid: 'var(--accent-solid)',
        },
        brass: 'var(--brass)',

        border: {
          subtle: 'var(--border-subtle)',
          DEFAULT: 'var(--border-default)',
          strong: 'var(--border-strong)',
        },
        
        text: {
          primary: 'rgb(var(--text-primary-rgb) / <alpha-value>)',
          secondary: 'rgb(var(--text-secondary-rgb) / <alpha-value>)',
          tertiary: 'rgb(var(--text-tertiary-rgb) / <alpha-value>)',
          inverse: 'var(--text-inverse)',
        },

        risk: {
          critical: 'rgb(var(--risk-critical-rgb) / <alpha-value>)',
          high: 'rgb(var(--risk-high-rgb) / <alpha-value>)',
          moderate: 'rgb(var(--risk-moderate-rgb) / <alpha-value>)',
          low: 'rgb(var(--risk-low-rgb) / <alpha-value>)',
        },

        info: 'rgb(var(--status-info-rgb) / <alpha-value>)',
        success: 'rgb(var(--status-success-rgb) / <alpha-value>)',
        warning: 'rgb(var(--status-warning-rgb) / <alpha-value>)',
        error: 'rgb(var(--status-error-rgb) / <alpha-value>)',

        status: {
          info: 'rgb(var(--status-info-rgb) / <alpha-value>)',
          success: 'rgb(var(--status-success-rgb) / <alpha-value>)',
          warning: 'rgb(var(--status-warning-rgb) / <alpha-value>)',
          error: 'rgb(var(--status-error-rgb) / <alpha-value>)',
        },
      },
      borderColor: {
        DEFAULT: 'var(--border-default)',
        subtle: 'var(--border-subtle)',
        strong: 'var(--border-strong)',
      },
      
      fontFamily: {
        sans: ['IBM Plex Sans', 'system-ui', 'sans-serif'],
        mono: ['IBM Plex Mono', 'ui-monospace', 'monospace'],
      },

      fontSize: {
        // Precise enterprise scale: dense, readable, constrained
        'xs': ['12px', { lineHeight: '16px', letterSpacing: '0em' }],
        'sm': ['13px', { lineHeight: '20px', letterSpacing: '0em' }],       // Primary UI text
        'base': ['14px', { lineHeight: '20px', letterSpacing: '-0.005em' }], // Emphasized body
        'lg': ['16px', { lineHeight: '24px', letterSpacing: '-0.01em' }],    // Section titles
        'xl': ['18px', { lineHeight: '28px', letterSpacing: '-0.015em' }],   // Modals / Overlays
        '2xl': ['20px', { lineHeight: '28px', letterSpacing: '-0.01em' }],   // Page titles (Max size)
        '3xl': ['28px', { lineHeight: '34px', letterSpacing: '-0.01em' }],   // Top-level metrics only
      },

      fontWeight: {
        normal: '400',
        medium: '500',
        semibold: '600',
        // Bold/700+ omitted to enforce enterprise restraint
      },

      borderRadius: {
        'none': '0',
        'sm': '2px',
        'DEFAULT': '4px',
        'md': '6px',
        'lg': '6px',
        'xl': '6px',
        '2xl': '6px',
        '3xl': '6px',
        'full': '9999px',
      },

      // Ledger elevation: hairlines separate surfaces; shadow only for floating overlays.
      boxShadow: {
        'sm': 'none',
        'DEFAULT': 'none',
        'md': 'none',
        'lg': 'var(--shadow-pop)',
        'xl': 'var(--shadow-pop)',
        '2xl': 'var(--shadow-pop)',
        'pop': 'var(--shadow-pop)',
      },
    },
  },
  plugins: [],
}