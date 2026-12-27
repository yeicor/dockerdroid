package registry

import "encoding/base64"

func decodeStdBase64(b []byte) ([]byte, error) {
	return base64.StdEncoding.DecodeString(string(b))
}
