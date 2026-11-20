/** Keep response data only in memory for callers that need structured error details. */
export class ApiHttpError extends Error {
  readonly status: number;
  readonly body: unknown;

  constructor(status: number, message: string, body?: unknown) {
    super(message);
    this.name = 'ApiHttpError';
    this.status = status;
    this.body = body;
  }
}

export function isApiHttpErrorStatus(reason: unknown, status: number): reason is ApiHttpError {
  return reason instanceof ApiHttpError && reason.status === status;
}
