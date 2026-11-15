// Same-origin proxy to the API: no CORS, and the bearer token never leaves the browser/web origin.
// rewrites() is evaluated at build time, so API_URL is a Docker build arg.
export default {
  output: 'standalone',
  async rewrites() {
    return [{ source: '/api/:path*', destination: `${process.env.API_URL ?? 'http://localhost:8080'}/api/:path*` }];
  },
};
