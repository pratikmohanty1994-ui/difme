/** 4xx answers are final (unknown id, not allowed); only transient failures are retried, once. */
export const retryTransient = (n: number, e: unknown) => n < 1 && !((e as { status?: number }).status! >= 400 && (e as { status?: number }).status! < 500);
