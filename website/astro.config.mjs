import { defineConfig, passthroughImageService } from 'astro/config';
import starlight from '@astrojs/starlight';

export default defineConfig({
  image: {
    service: passthroughImageService(),
  },
  integrations: [
    starlight({
      title: 'Myboard',
      description:
        'Strictly offline, bilingual (German + English) Android keyboard with on-device transformer predictions and voice transcription.',
      favicon: '/favicon.png',
      logo: {
        src: './src/assets/myboard-icon.png',
        alt: 'Myboard',
      },
      customCss: ['./src/styles/custom.css'],
      social: [
        {
          icon: 'github',
          label: 'GitHub',
          href: 'https://github.com/drdanielbender/myboard',
        },
      ],
      defaultLocale: 'root',
      locales: {
        root: {
          label: 'English',
          lang: 'en',
        },
      },
      sidebar: [
        {
          label: 'User Guide',
          items: [
            { label: 'Getting Started', slug: 'guides/getting-started' },
            { label: 'Word Predictions & Autocorrect', slug: 'guides/word-predictions-and-correction' },
            { label: 'Personal Learned Dictionary', slug: 'guides/personal-dictionary' },
            { label: 'On-Device Voice Transcription', slug: 'guides/voice-transcription' },
            { label: 'Gestures, Popups & Ergonomics', slug: 'guides/keyboard-gestures-and-tips' },
            { label: 'Privacy & Offline Guarantees', slug: 'guides/privacy-and-offline' },
          ],
        },
        {
          label: 'Architecture & Reference',
          items: [
            { label: 'Origin & Upstream FlorisBoard', slug: 'reference/origin-and-upstream' },
            { label: 'System Architecture', slug: 'reference/architecture-overview' },
            { label: 'NLP & Correction Internals', slug: 'reference/nlp-engine-internals' },
            { label: 'Voice ASR & VAD Internals', slug: 'reference/asr-engine-internals' },
            { label: 'Building, Testing & Contributing', slug: 'reference/building-and-testing' },
          ],
        },
      ],
    }),
  ],
});
