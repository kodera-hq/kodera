/** Fixed application settings; provider credentials are never admitted here. */
export function configuration(environment) {
  const fail = () => { throw new Error('collaboration configuration refused') }
  const admitted = new Set(['KODERA_COLLAB_TICKET_KEY', 'GPG_KEY'])
  for (const name of Object.keys(environment)) {
    if (/(?:^|_)(?:API)?KEYS?(?:_|$)|APIKEY|SECRET|PASSW(?:OR)?D|TOKEN|CREDENTIAL|PRIVATE|(?:^|_)PAT(?:_|$)/i.test(name) && !admitted.has(name)) fail()
  }
  const encoded = environment.KODERA_COLLAB_TICKET_KEY
  if (typeof encoded !== 'string' || !/^[A-Za-z0-9_-]+={0,2}$/.test(encoded)) fail()
  const key = Buffer.from(encoded, 'base64url')
  const stripped = encoded.endsWith('==') ? encoded.slice(0, -2) : encoded.endsWith('=') ? encoded.slice(0, -1) : encoded
  if (key.length !== 32 || key.toString('base64url') !== stripped) fail()
  const connectionString = environment.DATABASE_URL
  try {
    const database = new URL(connectionString)
    if (!['postgres:', 'postgresql:'].includes(database.protocol) || !database.hostname || !database.username || !database.password || database.pathname === '/' || database.search || database.hash) fail()
  } catch { fail() }
  if (environment.PGOPTIONS) fail()
  const declared = environment.KODERA_COLLAB_ALLOWED_ORIGINS
  if (typeof declared !== 'string') fail()
  const origins = new Set(declared.split(','))
  if (origins.size < 1 || origins.size > 8) fail()
  for (const entry of origins) {
    try {
      const value = new URL(entry)
      if (value.protocol !== 'https:' || value.origin !== entry || value.hostname.includes('*')) fail()
    } catch { fail() }
  }
  const port = environment.KODERA_COLLAB_PORT === undefined ? 8098 : Number(environment.KODERA_COLLAB_PORT)
  if (!Number.isInteger(port) || port < 1 || port > 65535) fail()
  function limit(name, fallback, maximum) {
    const value = environment[name]
    if (value === undefined) return fallback
    if (!/^[1-9][0-9]{0,3}$/.test(value) || Number(value) > maximum) fail()
    return Number(value)
  }
  // Each socket may buffer 2 MiB outbound, so 64 fit the default 768 MiB container beside the
  // worker heaps. Raise the total only together with the container memory limit.
  const maxConnections = limit('KODERA_COLLAB_MAX_CONNECTIONS', 64, 4096)
  const maxConnectionsPerOrg = limit('KODERA_COLLAB_MAX_CONNECTIONS_PER_ORG', Math.min(32, maxConnections), maxConnections)
  return {key, connectionString, origins, port, maxConnections, maxConnectionsPerOrg}
}
