/** Preserve only the HTTP status and safe response detail; never retain bearer credentials. */
export class ApiHttpError extends Error {
  readonly status: number;

  constructor(status: number, message: string) {
    super(message);
    this.name = 'ApiHttpError';
    this.status = status;
  }
}

export function isApiHttpErrorStatus(reason: unknown, status: number): reason is ApiHttpError {
  return reason instanceof ApiHttpError && reason.status === status;
}
