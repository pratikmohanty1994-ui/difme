//! The phone's own key hardware behind [`Tee`]: Android Keystore (StrongBox, else the TEE's KeyMint) and Apple's Secure
//! Enclave. Private keys are made there and never leave: the app holds names, public keys and signatures.
//!
//! The one key that is in the app's memory is the AES key that seals its files. It is stored wrapped by a hardware key,
//! because the Secure Enclave has no AES with associated data. A phone without usable key hardware keeps the software store.

use crate::Error;
use crate::tee::{SecurityLevel, Tee};
use aes_gcm::aead::{Aead, KeyInit, Payload};
use p256::ecdsa::{Signature, VerifyingKey};
use std::sync::Mutex;

/// What a platform's key store does for us. Names are unique to one installation.
pub trait KeyChip: Send + Sync {
    /// Whether the key is there. An error says that the store did not answer, not that the key is gone.
    fn has(&self, name: &str) -> Result<bool, Error>;
    /// Makes a P-256 signing key. With a `challenge` the chip states what it knows about the key ([`KeyChip::proof`]).
    fn make_signing(&self, name: &str, challenge: Option<&[u8]>) -> Result<(), Error>;
    /// Makes the key that wraps the sealing key.
    fn make_wrapping(&self, name: &str) -> Result<(), Error>;
    /// The certificates the chip gave the key when it made it for a `challenge`, the key's own first (DER). Empty where
    /// there are none.
    fn proof(&self, _name: &str) -> Result<Vec<Vec<u8>>, Error> {
        Ok(Vec::new())
    }
    /// SEC1 uncompressed.
    fn public(&self, name: &str) -> Result<Vec<u8>, Error>;
    /// ECDSA P-256 / SHA-256, DER.
    fn sign(&self, name: &str, message: &[u8]) -> Result<Vec<u8>, Error>;
    fn wrap(&self, name: &str, key: &[u8]) -> Result<Vec<u8>, Error>;
    fn unwrap(&self, name: &str, wrapped: &[u8]) -> Result<Vec<u8>, Error>;
    /// Where this signing key really is, as the platform reports it.
    fn level(&self, name: &str) -> Result<SecurityLevel, Error>;
}

/// The phone's chip; `None` where the software store is all there is (desktop, tests).
pub fn chip() -> Option<Box<dyn KeyChip>> {
    #[cfg(target_os = "android")]
    return android::Keystore::new().map(|k| Box::new(k) as Box<dyn KeyChip>);
    #[cfg(target_os = "ios")]
    return Some(Box::new(ios::Enclave));
    #[cfg(not(any(target_os = "android", target_os = "ios")))]
    None
}

const MAGIC: &[u8] = b"difme-hardware-keys/1\n";
const PREFIX: usize = 16;

/// Keys in the phone's hardware.
pub struct HardwareTee {
    chip: Box<dyn KeyChip>,
    device_id: String,
    prefix: String,
    public: Vec<u8>,
    level: SecurityLevel,
    seal: aes_gcm::Aes256Gcm,
    making: Mutex<()>,
}

fn random<const N: usize>() -> Result<[u8; N], Error> {
    let mut b = [0u8; N];
    getrandom::fill(&mut b).map_err(|e| Error::Tee(format!("no OS randomness: {e}")))?;
    Ok(b)
}

impl HardwareTee {
    /// Makes the keys, and what the app stores to find them again. Names are random, so keys that an earlier
    /// installation left in the store are never taken for ours.
    pub fn create(chip: Box<dyn KeyChip>, device_id: &str) -> Result<(Self, Vec<u8>), Error> {
        let prefix: String = random::<{ PREFIX / 2 }>()?.iter().map(|b| format!("{b:02x}")).collect();
        chip.make_signing(&name(&prefix, "device"), Some(&challenge(device_id)))?;
        chip.make_wrapping(&name(&prefix, "seal"))?;
        let wrapped = chip.wrap(&name(&prefix, "seal"), &random::<32>()?)?;
        let file = [MAGIC, prefix.as_bytes(), &wrapped].concat();
        let tee = Self::open(chip, device_id, &file)?;
        // a store that can't do this now would lock its owner out later
        let sig = tee.sign(b"difme self test")?;
        use p256::ecdsa::signature::Verifier as _;
        VerifyingKey::from_sec1_bytes(&tee.public)
            .and_then(|k| k.verify(b"difme self test", &Signature::from_slice(&sig)?))
            .map_err(|_| Error::Tee("the key store's signature does not verify".into()))?;
        Ok((tee, file))
    }

    /// Finds the keys `file` names. [`Error::KeysGone`]: the store answered that it does not have them, as on another
    /// phone that this one's files were copied to.
    pub fn open(chip: Box<dyn KeyChip>, device_id: &str, file: &[u8]) -> Result<Self, Error> {
        let rest = file.strip_prefix(MAGIC).filter(|r| r.len() > PREFIX).ok_or_else(|| Error::Tee("unreadable key file".into()))?;
        let (prefix, wrapped) = rest.split_at(PREFIX);
        let prefix = std::str::from_utf8(prefix).map_err(|_| Error::Tee("unreadable key file".into()))?.to_string();
        let (device, seal) = (name(&prefix, "device"), name(&prefix, "seal"));
        if !chip.has(&device)? || !chip.has(&seal)? {
            return Err(Error::KeysGone);
        }
        let key = chip.unwrap(&seal, wrapped)?;
        let seal = aes_gcm::Aes256Gcm::new_from_slice(&key).map_err(|_| Error::Tee("unreadable key file".into()))?;
        let (public, level) = (chip.public(&device)?, chip.level(&device)?);
        Ok(HardwareTee { chip, device_id: device_id.into(), prefix, public, level, seal, making: Mutex::new(()) })
    }

    fn holder(&self, alias: &str) -> Result<String, Error> {
        if alias.is_empty() || alias.len() > 128 {
            return Err(Error::Tee("holder key alias must be 1-128 bytes".into()));
        }
        let n = name(&self.prefix, &format!("holder.{alias}"));
        let _one = self.making.lock().unwrap_or_else(|e| e.into_inner()); // making a key twice would replace it
        if !self.chip.has(&n)? {
            self.chip.make_signing(&n, None)?;
        }
        Ok(n)
    }

    fn raw(&self, name: &str, message: &[u8]) -> Result<Vec<u8>, Error> {
        let der = self.chip.sign(name, message)?;
        Ok(Signature::from_der(&der).map_err(|_| Error::Tee("the key store gave no ECDSA signature".into()))?.to_vec())
    }
}

/// What the chip puts into its statement about the phone's key, so that the statement is about this phone at the bank.
fn challenge(device_id: &str) -> [u8; 32] {
    use sha2::Digest as _;
    sha2::Sha256::digest(format!("difme-phone-key/1\n{device_id}")).into()
}

fn name(prefix: &str, key: &str) -> String {
    format!("difme.{prefix}.{key}")
}

impl Tee for HardwareTee {
    fn device_id(&self) -> &str {
        &self.device_id
    }

    fn security_level(&self) -> SecurityLevel {
        self.level
    }

    fn public_key_sec1(&self) -> Vec<u8> {
        self.public.clone()
    }

    fn key_proof(&self) -> Vec<Vec<u8>> {
        self.chip.proof(&name(&self.prefix, "device")).unwrap_or_default()
    }

    fn sign(&self, message: &[u8]) -> Result<Vec<u8>, Error> {
        self.raw(&name(&self.prefix, "device"), message)
    }

    fn holder_key(&self, alias: &str) -> Result<Vec<u8>, Error> {
        self.chip.public(&self.holder(alias)?)
    }

    fn holder_sign(&self, alias: &str, message: &[u8]) -> Result<Vec<u8>, Error> {
        self.raw(&self.holder(alias)?, message)
    }

    fn seal(&self, aad: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, Error> {
        let nonce = random::<12>()?;
        let ct = self.seal.encrypt(&nonce.into(), Payload { msg: plaintext, aad }).map_err(|_| Error::Tee("seal failed".into()))?;
        Ok([&nonce[..], &ct].concat())
    }

    fn unseal(&self, aad: &[u8], sealed: &[u8]) -> Result<Vec<u8>, Error> {
        let (nonce, ct) = sealed.split_first_chunk::<12>().ok_or_else(|| Error::Tee("sealed blob is too short".into()))?;
        self.seal
            .decrypt(&(*nonce).into(), Payload { msg: ct, aad })
            .map_err(|_| Error::Tee("sealed blob does not open under this key store (tampered, or another device)".into()))
    }
}

#[cfg(target_os = "android")]
pub mod android {
    //! `AndroidKeyStore` over JNI. Only classes of the system are used, so no Kotlin of ours is needed.
    use super::*;
    use jni::objects::{JByteArray, JObject, JString, JValue};
    use jni::{JNIEnv, JavaVM};
    use std::sync::OnceLock;

    static VM: OnceLock<JavaVM> = OnceLock::new();

    /// The app's `JNI_OnLoad` gives us the virtual machine.
    ///
    /// # Safety
    /// `vm` is the pointer Android passed to `JNI_OnLoad`.
    pub unsafe fn on_load(vm: *mut std::ffi::c_void) {
        if let Ok(vm) = unsafe { JavaVM::from_raw(vm.cast()) } {
            let _ = VM.set(vm);
        }
    }

    pub struct Keystore(&'static JavaVM);

    const STORE: &str = "AndroidKeyStore";
    const SIGN: i32 = 4; // KeyProperties.PURPOSE_*
    const ENCRYPT_DECRYPT: i32 = 1 | 2;
    const BUILDER: &str = "android/security/keystore/KeyGenParameterSpec$Builder";
    const SPEC: &str = "Ljava/security/spec/AlgorithmParameterSpec;";

    type J<T> = jni::errors::Result<T>;

    impl Keystore {
        pub fn new() -> Option<Self> {
            VM.get().map(Keystore)
        }

        /// Runs `f` on this thread. A Java exception is cleared and becomes the error's text.
        fn java<T>(&self, f: impl FnOnce(&mut JNIEnv) -> J<T>) -> Result<T, Error> {
            let mut env = self.0.attach_current_thread().map_err(|e| Error::Tee(e.to_string()))?;
            let r = env.with_local_frame(64, f);
            r.map_err(|e| {
                let thrown = env.exception_occurred().ok().filter(|t| !t.is_null());
                let _ = env.exception_clear();
                let said = thrown.and_then(|t| {
                    let s = env.call_method(&t, "toString", "()Ljava/lang/String;", &[]).and_then(|v| v.l()).ok()?;
                    env.get_string(&JString::from(s)).ok().map(String::from)
                });
                let _ = env.exception_clear();
                Error::Tee(format!("Android Keystore: {}", said.unwrap_or_else(|| e.to_string())))
            })
        }
    }

    /// `Class.getInstance(algorithm, provider)`, or without the provider when it is empty.
    fn instance<'a>(env: &mut JNIEnv<'a>, class: &str, algorithm: &str, provider: &str) -> J<JObject<'a>> {
        let a = env.new_string(algorithm)?;
        if provider.is_empty() {
            return env.call_static_method(class, "getInstance", format!("(Ljava/lang/String;)L{class};"), &[(&a).into()])?.l();
        }
        let p = env.new_string(provider)?;
        env.call_static_method(class, "getInstance", format!("(Ljava/lang/String;Ljava/lang/String;)L{class};"), &[(&a).into(), (&p).into()])?.l()
    }

    fn store<'a>(env: &mut JNIEnv<'a>) -> J<JObject<'a>> {
        let ks = instance(env, "java/security/KeyStore", STORE, "")?;
        env.call_method(&ks, "load", "(Ljava/security/KeyStore$LoadStoreParameter;)V", &[JValue::Object(&JObject::null())])?;
        Ok(ks)
    }

    fn key<'a>(env: &mut JNIEnv<'a>, name: &str) -> J<JObject<'a>> {
        let ks = store(env)?;
        let n = env.new_string(name)?;
        env.call_method(&ks, "getKey", "(Ljava/lang/String;[C)Ljava/security/Key;", &[(&n).into(), JValue::Object(&JObject::null())])?.l()
    }

    fn builder<'a>(env: &mut JNIEnv<'a>, name: &str, purposes: i32) -> J<JObject<'a>> {
        let n = env.new_string(name)?;
        env.new_object(BUILDER, "(Ljava/lang/String;I)V", &[(&n).into(), purposes.into()])
    }

    fn set_one(env: &mut JNIEnv, b: &JObject, method: &str, value: &str) -> J<()> {
        let v = env.new_string(value)?;
        let l = env.new_object_array(1, "java/lang/String", &v)?;
        env.call_method(b, method, format!("([Ljava/lang/String;)L{BUILDER};"), &[(&l).into()])?;
        Ok(())
    }

    fn build<'a>(env: &mut JNIEnv<'a>, b: &JObject) -> J<JObject<'a>> {
        env.call_method(b, "build", "()Landroid/security/keystore/KeyGenParameterSpec;", &[])?.l()
    }

    fn sdk(env: &mut JNIEnv) -> J<i32> {
        env.get_static_field("android/os/Build$VERSION", "SDK_INT", "I")?.i()
    }

    fn bytes(env: &mut JNIEnv, o: JObject) -> J<Vec<u8>> {
        env.convert_byte_array(JByteArray::from(o))
    }

    fn signing(env: &mut JNIEnv, name: &str, strongbox: bool, challenge: Option<&[u8]>) -> J<()> {
        let g = instance(env, "java/security/KeyPairGenerator", "EC", STORE)?;
        let b = builder(env, name, SIGN)?;
        let curve = env.new_string("secp256r1")?;
        let curve = env.new_object("java/security/spec/ECGenParameterSpec", "(Ljava/lang/String;)V", &[(&curve).into()])?;
        env.call_method(&b, "setAlgorithmParameterSpec", format!("({SPEC})L{BUILDER};"), &[(&curve).into()])?;
        set_one(env, &b, "setDigests", "SHA-256")?;
        if let Some(c) = challenge {
            let c = env.byte_array_from_slice(c)?;
            env.call_method(&b, "setAttestationChallenge", format!("([B)L{BUILDER};"), &[(&c).into()])?;
        }
        if strongbox {
            env.call_method(&b, "setIsStrongBoxBacked", format!("(Z)L{BUILDER};"), &[true.into()])?;
        }
        let spec = build(env, &b)?;
        env.call_method(&g, "initialize", format!("({SPEC})V"), &[(&spec).into()])?;
        env.call_method(&g, "generateKeyPair", "()Ljava/security/KeyPair;", &[])?;
        Ok(())
    }

    impl KeyChip for Keystore {
        fn has(&self, name: &str) -> Result<bool, Error> {
            self.java(|env| {
                let ks = store(env)?;
                let n = env.new_string(name)?;
                env.call_method(&ks, "containsAlias", "(Ljava/lang/String;)Z", &[(&n).into()])?.z()
            })
        }

        fn make_signing(&self, name: &str, challenge: Option<&[u8]>) -> Result<(), Error> {
            // StrongBox from Android 9, where the phone has one; else the TEE. A key without a proof only where the
            // phone gives none at all: some need the network for it, and some old ones never could
            let strongbox = self.java(sdk)? >= 28;
            for challenge in challenge.map(Some).into_iter().chain([None]) {
                if strongbox && self.java(|env| signing(env, name, true, challenge)).is_ok() || self.java(|env| signing(env, name, false, challenge)).is_ok() {
                    return Ok(());
                }
            }
            self.java(|env| signing(env, name, false, None))
        }

        fn proof(&self, name: &str) -> Result<Vec<Vec<u8>>, Error> {
            self.java(|env| {
                let ks = store(env)?;
                let n = env.new_string(name)?;
                let l = env.call_method(&ks, "getCertificateChain", "(Ljava/lang/String;)[Ljava/security/cert/Certificate;", &[(&n).into()])?.l()?;
                if l.is_null() {
                    return Ok(Vec::new());
                }
                let l = jni::objects::JObjectArray::from(l);
                let mut out = Vec::new();
                for i in 0..env.get_array_length(&l)? {
                    let c = env.get_object_array_element(&l, i)?;
                    let e = env.call_method(&c, "getEncoded", "()[B", &[])?.l()?;
                    out.push(bytes(env, e)?);
                }
                // one certificate alone is the store's own label for the key and proves nothing
                Ok(if out.len() > 1 { out } else { Vec::new() })
            })
        }

        fn make_wrapping(&self, name: &str) -> Result<(), Error> {
            self.java(|env| {
                let g = instance(env, "javax/crypto/KeyGenerator", "AES", STORE)?;
                let b = builder(env, name, ENCRYPT_DECRYPT)?;
                set_one(env, &b, "setBlockModes", "GCM")?;
                set_one(env, &b, "setEncryptionPaddings", "NoPadding")?;
                env.call_method(&b, "setKeySize", format!("(I)L{BUILDER};"), &[256.into()])?;
                let spec = build(env, &b)?;
                env.call_method(&g, "init", format!("({SPEC})V"), &[(&spec).into()])?;
                env.call_method(&g, "generateKey", "()Ljavax/crypto/SecretKey;", &[])?;
                Ok(())
            })
        }

        fn public(&self, name: &str) -> Result<Vec<u8>, Error> {
            let spki = self.java(|env| {
                let ks = store(env)?;
                let n = env.new_string(name)?;
                let c = env.call_method(&ks, "getCertificate", "(Ljava/lang/String;)Ljava/security/cert/Certificate;", &[(&n).into()])?.l()?;
                let k = env.call_method(&c, "getPublicKey", "()Ljava/security/PublicKey;", &[])?.l()?;
                let e = env.call_method(&k, "getEncoded", "()[B", &[])?.l()?;
                bytes(env, e)
            })?;
            // a P-256 SubjectPublicKeyInfo ends with the uncompressed point
            let point = spki.last_chunk::<65>().filter(|p| spki.len() == 91 && VerifyingKey::from_sec1_bytes(&p[..]).is_ok());
            Ok(point.ok_or_else(|| Error::Tee("Android Keystore: not a P-256 key".into()))?.to_vec())
        }

        fn sign(&self, name: &str, message: &[u8]) -> Result<Vec<u8>, Error> {
            self.java(|env| {
                let k = key(env, name)?;
                let s = instance(env, "java/security/Signature", "SHA256withECDSA", "")?;
                env.call_method(&s, "initSign", "(Ljava/security/PrivateKey;)V", &[(&k).into()])?;
                let m = env.byte_array_from_slice(message)?;
                env.call_method(&s, "update", "([B)V", &[(&m).into()])?;
                let sig = env.call_method(&s, "sign", "()[B", &[])?.l()?;
                bytes(env, sig)
            })
        }

        fn wrap(&self, name: &str, plain: &[u8]) -> Result<Vec<u8>, Error> {
            self.java(|env| {
                let k = key(env, name)?;
                let c = instance(env, "javax/crypto/Cipher", "AES/GCM/NoPadding", "")?;
                env.call_method(&c, "init", "(ILjava/security/Key;)V", &[1.into(), (&k).into()])?;
                let iv = env.call_method(&c, "getIV", "()[B", &[])?.l()?;
                let mut out = bytes(env, iv)?;
                let p = env.byte_array_from_slice(plain)?;
                let ct = env.call_method(&c, "doFinal", "([B)[B", &[(&p).into()])?.l()?;
                out.extend(bytes(env, ct)?);
                Ok(out)
            })
        }

        fn unwrap(&self, name: &str, wrapped: &[u8]) -> Result<Vec<u8>, Error> {
            let (iv, ct) = wrapped.split_at_checked(12).ok_or_else(|| Error::Tee("unreadable key file".into()))?;
            self.java(|env| {
                let k = key(env, name)?;
                let iv = env.byte_array_from_slice(iv)?;
                let spec = env.new_object("javax/crypto/spec/GCMParameterSpec", "(I[B)V", &[128.into(), (&iv).into()])?;
                let c = instance(env, "javax/crypto/Cipher", "AES/GCM/NoPadding", "")?;
                env.call_method(&c, "init", format!("(ILjava/security/Key;{SPEC})V"), &[2.into(), (&k).into(), (&spec).into()])?;
                let ct = env.byte_array_from_slice(ct)?;
                let p = env.call_method(&c, "doFinal", "([B)[B", &[(&ct).into()])?.l()?;
                bytes(env, p)
            })
        }

        fn level(&self, name: &str) -> Result<SecurityLevel, Error> {
            self.java(|env| {
                let k = key(env, name)?;
                let f = instance(env, "java/security/KeyFactory", "EC", STORE)?;
                let class = env.find_class("android/security/keystore/KeyInfo")?;
                let info = env
                    .call_method(&f, "getKeySpec", "(Ljava/security/Key;Ljava/lang/Class;)Ljava/security/spec/KeySpec;", &[(&k).into(), (&class).into()])?
                    .l()?;
                Ok(if sdk(env)? >= 31 {
                    match env.call_method(&info, "getSecurityLevel", "()I", &[])?.i()? {
                        2 => SecurityLevel::StrongBox,
                        1 => SecurityLevel::TrustedEnvironment,
                        _ => SecurityLevel::Software,
                    }
                } else if env.call_method(&info, "isInsideSecureHardware", "()Z", &[])?.z()? {
                    SecurityLevel::TrustedEnvironment
                } else {
                    SecurityLevel::Software
                })
            })
        }
    }
}

#[cfg(target_os = "ios")]
mod ios {
    //! P-256 keys in the Secure Enclave, found by label in the app's keychain. They are of this phone only and usable once
    //! it was unlocked after a restart. An app that is not signed has no keychain: making a key fails there.
    use super::*;
    use core_foundation::base::{CFType, TCFType};
    use core_foundation::boolean::CFBoolean;
    use core_foundation::dictionary::CFDictionary;
    use core_foundation::number::CFNumber;
    use core_foundation::string::{CFString, CFStringRef};
    use security_framework::access_control::{ProtectionMode, SecAccessControl};
    use security_framework::item::{ItemClass, ItemSearchOptions, KeyClass, Limit, Reference, SearchResult};
    use security_framework::key::{Algorithm, SecKey};
    use security_framework_sys::access_control::kSecAccessControlPrivateKeyUsage;
    use security_framework_sys::base::errSecItemNotFound;
    use security_framework_sys::item::{
        kSecAttrAccessControl, kSecAttrIsPermanent, kSecAttrKeySizeInBits, kSecAttrKeyType, kSecAttrKeyTypeECSECPrimeRandom, kSecAttrLabel, kSecAttrTokenID,
        kSecAttrTokenIDSecureEnclave, kSecPrivateKeyAttrs,
    };

    pub struct Enclave;

    const WRAP: Algorithm = Algorithm::ECIESEncryptionCofactorVariableIVX963SHA256AESGCM;

    fn failed(e: impl std::fmt::Display) -> Error {
        Error::Tee(format!("Secure Enclave: {e}"))
    }

    fn find(name: &str) -> Result<Option<SecKey>, Error> {
        let mut q = ItemSearchOptions::new();
        q.class(ItemClass::key()).key_class(KeyClass::private()).label(name).load_refs(true).limit(Limit::Max(1));
        match q.search() {
            Ok(l) => Ok(l.into_iter().find_map(|r| if let SearchResult::Ref(Reference::Key(k)) = r { Some(k) } else { None })),
            Err(e) if e.code() == errSecItemNotFound => Ok(None),
            Err(e) => Err(failed(e)),
        }
    }

    fn need(name: &str) -> Result<SecKey, Error> {
        find(name)?.ok_or_else(|| failed("no such key"))
    }

    fn public(k: &SecKey) -> Result<SecKey, Error> {
        k.public_key().ok_or_else(|| failed("no public key"))
    }

    impl KeyChip for Enclave {
        fn has(&self, name: &str) -> Result<bool, Error> {
            Ok(find(name)?.is_some())
        }

        fn make_signing(&self, name: &str, _challenge: Option<&[u8]>) -> Result<(), Error> {
            let access = SecAccessControl::create_with_protection(Some(ProtectionMode::AccessibleAfterFirstUnlockThisDeviceOnly), kSecAccessControlPrivateKeyUsage).map_err(failed)?;
            // SAFETY: these are constants of the Security framework
            let k = |r: CFStringRef| unsafe { CFString::wrap_under_get_rule(r) };
            let attributes = unsafe {
                let private: CFDictionary<CFString, CFType> = CFDictionary::from_CFType_pairs(&[
                    (k(kSecAttrIsPermanent), CFBoolean::true_value().as_CFType()),
                    (k(kSecAttrAccessControl), access.as_CFType()),
                    (k(kSecAttrLabel), CFString::new(name).as_CFType()),
                ]);
                CFDictionary::<CFString, CFType>::from_CFType_pairs(&[
                    (k(kSecAttrKeyType), k(kSecAttrKeyTypeECSECPrimeRandom).as_CFType()),
                    (k(kSecAttrKeySizeInBits), CFNumber::from(256).as_CFType()),
                    (k(kSecAttrTokenID), k(kSecAttrTokenIDSecureEnclave).as_CFType()),
                    (k(kSecPrivateKeyAttrs), private.as_CFType()),
                ])
            };
            // not SecKey::new: on iOS it leaves the private key's attributes out, so the key would not be kept
            #[allow(deprecated)]
            SecKey::generate(attributes.into_untyped()).map_err(failed)?;
            Ok(())
        }

        fn make_wrapping(&self, name: &str) -> Result<(), Error> {
            self.make_signing(name, None) // the Enclave's P-256 keys agree on keys too, which is what wraps
        }

        fn public(&self, name: &str) -> Result<Vec<u8>, Error> {
            Ok(public(&need(name)?)?.external_representation().ok_or_else(|| failed("no public key"))?.to_vec())
        }

        fn sign(&self, name: &str, message: &[u8]) -> Result<Vec<u8>, Error> {
            need(name)?.create_signature(Algorithm::ECDSASignatureMessageX962SHA256, message).map_err(failed)
        }

        fn wrap(&self, name: &str, key: &[u8]) -> Result<Vec<u8>, Error> {
            public(&need(name)?)?.encrypt_data(WRAP, key).map_err(failed)
        }

        fn unwrap(&self, name: &str, wrapped: &[u8]) -> Result<Vec<u8>, Error> {
            need(name)?.decrypt_data(WRAP, wrapped).map_err(failed)
        }

        fn level(&self, _name: &str) -> Result<SecurityLevel, Error> {
            Ok(SecurityLevel::SecureEnclave)
        }
    }
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use p256::ecdsa::SigningKey;
    use p256::ecdsa::signature::Signer as _;
    use std::collections::HashMap;
    use std::sync::Arc;

    /// A chip that outlives the app, as a phone's does.
    #[derive(Clone, Default)]
    pub struct FakeChip {
        pub keys: Arc<Mutex<HashMap<String, SigningKey>>>,
        pub down: Arc<Mutex<bool>>,
        proofs: Arc<Mutex<HashMap<String, Vec<u8>>>>,
    }

    impl FakeChip {
        fn key(&self, name: &str) -> Result<SigningKey, Error> {
            if *self.down.lock().unwrap() {
                return Err(Error::Tee("locked".into()));
            }
            self.keys.lock().unwrap().get(name).cloned().ok_or_else(|| Error::Tee("no such key".into()))
        }
        fn aes(&self, name: &str) -> Result<aes_gcm::Aes256Gcm, Error> {
            Ok(aes_gcm::Aes256Gcm::new(&self.key(name)?.to_bytes()))
        }
    }

    impl KeyChip for FakeChip {
        fn has(&self, name: &str) -> Result<bool, Error> {
            if *self.down.lock().unwrap() {
                return Err(Error::Tee("locked".into()));
            }
            Ok(self.keys.lock().unwrap().contains_key(name))
        }
        fn make_signing(&self, name: &str, challenge: Option<&[u8]>) -> Result<(), Error> {
            if *self.down.lock().unwrap() {
                return Err(Error::Tee("locked".into()));
            }
            assert!(self.keys.lock().unwrap().insert(name.into(), SigningKey::from_slice(&random::<32>()?).unwrap()).is_none(), "{name} replaced");
            if let Some(c) = challenge {
                self.proofs.lock().unwrap().insert(name.into(), c.to_vec());
            }
            Ok(())
        }
        fn make_wrapping(&self, name: &str) -> Result<(), Error> {
            self.make_signing(name, None)
        }
        fn public(&self, name: &str) -> Result<Vec<u8>, Error> {
            Ok(self.key(name)?.verifying_key().to_encoded_point(false).as_bytes().to_vec())
        }
        fn sign(&self, name: &str, message: &[u8]) -> Result<Vec<u8>, Error> {
            let s: Signature = self.key(name)?.sign(message);
            Ok(s.to_der().as_bytes().to_vec())
        }
        fn wrap(&self, name: &str, key: &[u8]) -> Result<Vec<u8>, Error> {
            Ok(self.aes(name)?.encrypt(&[0; 12].into(), key).unwrap())
        }
        fn unwrap(&self, name: &str, wrapped: &[u8]) -> Result<Vec<u8>, Error> {
            self.aes(name)?.decrypt(&[0; 12].into(), wrapped).map_err(|_| Error::Tee("wrapped by another key".into()))
        }
        fn proof(&self, name: &str) -> Result<Vec<Vec<u8>>, Error> {
            Ok(self.proofs.lock().unwrap().get(name).cloned().into_iter().collect())
        }
        fn level(&self, _: &str) -> Result<SecurityLevel, Error> {
            Ok(SecurityLevel::StrongBox)
        }
    }

    fn verifies(public: &[u8], message: &[u8], sig: &[u8]) -> bool {
        use p256::ecdsa::signature::Verifier as _;
        VerifyingKey::from_sec1_bytes(public).unwrap().verify(message, &Signature::from_slice(sig).unwrap()).is_ok()
    }

    #[test]
    fn keys_are_found_again_and_no_two_are_the_same() {
        let chip = FakeChip::default();
        let (a, file) = HardwareTee::create(Box::new(chip.clone()), "d").unwrap();
        assert!(verifies(&a.public_key_sec1(), b"m", &a.sign(b"m").unwrap()));
        // the chip speaks about the phone's own key alone, and names this phone: the bank works out the same (KeyProofTest)
        assert_eq!(a.key_proof().iter().map(|c| crate::integrity::hex(c)).collect::<Vec<_>>(), ["7f00bc193f6576c75db55fb985f5d40444c9139e4b2c3355c80d7b375986f560"]);
        let holder = a.holder_key("human").unwrap();
        assert!(verifies(&holder, b"m", &a.holder_sign("human", b"m").unwrap()));
        assert_ne!(holder, a.public_key_sec1());
        assert_ne!(holder, a.holder_key("other").unwrap());
        let sealed = a.seal(b"aad", b"secret").unwrap();

        let b = HardwareTee::open(Box::new(chip.clone()), "d", &file).unwrap();
        assert_eq!((b.public_key_sec1(), b.holder_key("human").unwrap()), (a.public_key_sec1(), holder.clone()));
        assert_eq!(b.unseal(b"aad", &sealed).unwrap(), b"secret");
        assert!(b.unseal(b"other", &sealed).is_err());
        assert!(b.unseal(b"aad", &sealed[..5]).is_err());

        // installed again on the same phone: what the chip still has is not taken over
        let (c, _) = HardwareTee::create(Box::new(chip.clone()), "d").unwrap();
        assert_ne!(c.holder_key("human").unwrap(), holder);
        assert!(c.unseal(b"aad", &sealed).is_err());
    }

    #[test]
    fn gone_and_unavailable_are_told_apart() {
        let chip = FakeChip::default();
        let (_, file) = HardwareTee::create(Box::new(chip.clone()), "d").unwrap();
        assert!(matches!(HardwareTee::open(Box::new(FakeChip::default()), "d", &file), Err(Error::KeysGone)));
        *chip.down.lock().unwrap() = true;
        assert!(matches!(HardwareTee::open(Box::new(chip.clone()), "d", &file), Err(Error::Tee(_))));
        *chip.down.lock().unwrap() = false;
        assert!(HardwareTee::open(Box::new(chip), "d", b"nonsense").is_err());
    }

    #[test]
    fn many_threads_make_one_holder_key() {
        let (t, _) = HardwareTee::create(Box::new(FakeChip::default()), "d").unwrap();
        let l: Vec<_> = std::thread::scope(|s| (0..8).map(|_| s.spawn(|| t.holder_key("human").unwrap())).collect::<Vec<_>>().into_iter().map(|h| h.join().unwrap()).collect());
        assert!(l.iter().all(|k| *k == l[0]));
    }
}
