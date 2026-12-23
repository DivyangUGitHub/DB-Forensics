'use client';
import { useMutation, useQueryClient } from '@tanstack/react-query';
import type { QueryKey } from '@tanstack/react-query';
import { toast } from 'sonner';
import { ApiError } from '@/lib/session';

/**
 * A button-sized write: runs, refreshes the listed queries, and reports the outcome in a toast (an ARIA live region, so
 * screen readers hear it too). Errors stay on the mutation for inline display as well.
 */
export function useAction<V = void, R = unknown>(fn: (v: V) => Promise<R>, opts: {
  invalidate?: QueryKey[]; success?: string | ((r: R, v: V) => string | undefined); onSuccess?: (r: R, v: V) => void;
} = {}) {
  const qc = useQueryClient();
  return useMutation<R, Error, V>({
    mutationFn: fn,
    onSuccess: async (r, v) => {
      await Promise.all((opts.invalidate ?? []).map((k) => qc.invalidateQueries({ queryKey: k })));
      const msg = typeof opts.success === 'function' ? opts.success(r, v) : opts.success;
      if (msg) toast.success(msg);
      opts.onSuccess?.(r, v);
    },
    onError: (e) => {
      const retry = e instanceof ApiError && e.retryAfter ? ` Try again in ${e.retryAfter} s.` : '';
      toast.error(`${e.message}${retry}`);
    },
  });
}

export const post = (body?: unknown): RequestInit =>
  ({ method: 'POST', ...(body === undefined ? {} : { body: JSON.stringify(body) }) });
