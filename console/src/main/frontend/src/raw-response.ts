/** Only successful configuration exports use the API's raw response path. */
export function isRawConfigurationExport(path: string, method: string): boolean {
  return (method === 'GET' && path.startsWith('/export?'))
    || (method === 'POST' && path.startsWith('/export/selective?'));
}

/** Paths whose successful response is displayed or saved without JSON number coercion. */
export function wantsRawApiResponse(path: string, method: string): boolean {
  return (method === 'GET' && path.startsWith('/audit/export?'))
    || (method === 'GET' && /^\/(?:teams\/[^/?#]+\/)?llm\/(usage(?:\?|$)|quota-policies$|quotas\/(?:callers|models|targets)\/[^/?#]+$)/.test(path))
    || (method === 'GET' && /^\/llm\/providers\/[^/?#]+\/accounts$/.test(path))
    || (method === 'PUT' && /^\/llm\/providers\/[^/?#]+\/accounts\/secondary$/.test(path))
    || isRawConfigurationExport(path, method)
    || (method === 'POST' && /^\/a2a\/[^/?#]+\/invoke$/.test(path));
}
