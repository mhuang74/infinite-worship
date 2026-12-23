export const BUILD_TIME = process.env.NEXT_PUBLIC_BUILD_TIME ?? '';
export const COMMIT_SHA = process.env.NEXT_PUBLIC_COMMIT_SHA || 'unknown';
export const DEPLOY_ENV = process.env.NEXT_PUBLIC_DEPLOY_ENV || 'unknown';
export const IS_PRODUCTION_DEPLOY = DEPLOY_ENV === 'production';

const DEPLOY_ENV_LABELS: Record<string, string> = {
  production: 'Production',
  preview: 'Preview',
  development: 'Development',
  local: 'Local build',
};

export const DEPLOY_ENV_LABEL = DEPLOY_ENV_LABELS[DEPLOY_ENV] ?? DEPLOY_ENV;

export const SHORT_COMMIT_SHA = COMMIT_SHA === 'unknown' ? 'unknown' : COMMIT_SHA.slice(0, 7);

export function formatBuildTime(iso: string): string {
  if (!iso) return 'unknown';
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) return 'unknown';
  return `${date.toISOString().slice(0, 16).replace('T', ' ')} UTC`;
}
