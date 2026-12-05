// SPDX-License-Identifier: Apache-2.0
// modulePaths: the count-once test runs the vendored rule 901 from source, whose imports resolve from this package.
module.exports = {
  preset: 'ts-jest',
  testEnvironment: 'node',
  testMatch: ['**/__tests__/**/*.test.ts'],
  modulePaths: ['<rootDir>/node_modules'],
  transform: { '^.+\\.ts$': ['ts-jest', { diagnostics: { exclude: ['**/vendor/**'] } }] },
};
