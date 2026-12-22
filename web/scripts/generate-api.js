import crypto from 'node:crypto'
import fs from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'
import AdmZip from 'adm-zip'

const sourceUrl = 'http://localhost:8080/api/openapi.zip'
const tmpFilePath = path.join(os.tmpdir(), `${crypto.randomUUID()}.zip`)
const generatePath = 'src/__generated'

console.log('Downloading ' + sourceUrl + '...')

const tmpFile = fs.createWriteStream(tmpFilePath)

http.get(sourceUrl, (response) => {
  response.pipe(tmpFile)
  tmpFile.on('finish', () => {
    tmpFile.close()
    console.log('File save success: ', tmpFilePath)

    if (fs.existsSync(generatePath)) {
      console.log('Removing existing generatePath...')
      fs.rmSync(generatePath, { recursive: true, force: true })
      console.log('Existing generatePath removed.')
    }

    console.log('Unzipping the file...')
    const zip = new AdmZip(tmpFilePath)
    zip.extractAllTo(generatePath, true)
    console.log('File unzipped successfully.')

    console.log('Removing temporary file...')
    fs.unlink(tmpFilePath, (err) => {
      if (err) {
        console.error('Error while removing temporary file:', err)
      } else {
        console.log('Temporary file removed.')
      }
    })
  })
})
