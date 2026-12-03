"""Create an Apple Development CSR and export the issued certificate on Windows."""
import argparse
import getpass
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.hazmat.primitives.serialization import pkcs12
from cryptography.x509.oid import NameOID


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('operation', choices=['csr', 'p12'])
    parser.add_argument('--directory', type=Path, default=Path('.ios-device/identity'))
    parser.add_argument('--certificate', type=Path)
    args = parser.parse_args()
    args.directory.mkdir(parents=True, exist_ok=True)
    key_path = args.directory / 'development.key'
    password = getpass.getpass('Local private-key password: ').encode()
    if not password:
        raise ValueError('Use a non-empty password')
    if args.operation == 'csr':
        if key_path.exists():
            raise ValueError('An identity already exists here; choose a new directory to create another')
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        key_path.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.BestAvailableEncryption(password)))
        subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, 'AJ Notes Development')])
        csr = x509.CertificateSigningRequestBuilder().subject_name(subject).sign(key, hashes.SHA256())
        (args.directory / 'development.csr').write_bytes(csr.public_bytes(serialization.Encoding.PEM))
        print('Upload development.csr when creating an Apple Development certificate in the developer portal.')
    else:
        if not args.certificate:
            parser.error('p12 requires --certificate with the Apple-issued .cer file')
        key = serialization.load_pem_private_key(key_path.read_bytes(), password)
        cert = x509.load_der_x509_certificate(args.certificate.read_bytes())
        if cert.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo) != key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo):
            raise ValueError('The certificate does not match this private key')
        p12_password = getpass.getpass('New P12 password for GitHub IOS_DEV_P12_PASSWORD: ').encode()
        if not p12_password:
            raise ValueError('Use a non-empty P12 password')
        (args.directory / 'development.p12').write_bytes(pkcs12.serialize_key_and_certificates(b'AJ Notes Development', key, cert, None, serialization.BestAvailableEncryption(p12_password)))
        print('development.p12 created. Store its base64 and password in GitHub environment secrets.')


if __name__ == '__main__':
    main()
