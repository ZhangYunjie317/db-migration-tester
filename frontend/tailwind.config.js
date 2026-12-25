/** @type {import('tailwindcss').Config} */
export default {
  content: ['./index.html', './src/**/*.{js,jsx,ts,tsx}'],
  corePlugins: {
    preflight: false,
  },
  theme: {
    extend: {
      colors: {
        brand: {
          DEFAULT: '#0f766e',
          hover: '#0d9488',
          deep: '#006e68',
          soft: '#f0fdfa',
        },
        ink: {
          DEFAULT: '#132a3e',
          muted: '#52687c',
        },
      },
      fontFamily: {
        mono: [
          'Consolas',
          '"SFMono-Regular"',
          'Menlo',
          'Monaco',
          '"Liberation Mono"',
          'monospace',
        ],
      },
      boxShadow: {
        'ui-xs': '0 1px 2px rgba(15, 23, 42, 0.05)',
        'ui-popover':
          '0 10px 28px -4px rgba(15, 23, 42, 0.14), 0 4px 10px -2px rgba(15, 23, 42, 0.06)',
        'ui-modal': '0 22px 54px -12px rgba(10, 28, 52, 0.28)',
      },
    },
  },
  plugins: [],
};
