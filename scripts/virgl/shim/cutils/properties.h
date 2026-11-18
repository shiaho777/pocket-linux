/* PocketLinux Android shim: property_get is a libcutils symbol. The NDK
 * exposes __system_property_get instead; wrap it with the same signature
 * mesa expects (returns length, writes into caller buffer). */
#ifndef POCKETLINUX_SHIM_PROPERTIES_H
#define POCKETLINUX_SHIM_PROPERTIES_H
#include <sys/system_properties.h>
#include <string.h>
#ifndef PROPERTY_VALUE_MAX
#define PROPERTY_VALUE_MAX 92
#endif
#ifndef PROPERTY_KEY_MAX
#define PROPERTY_KEY_MAX 32
#endif
static inline int property_get(const char *key, char *value, const char *default_value)
{
   int len = __system_property_get(key, value);
   if (len <= 0 && default_value) {
      strncpy(value, default_value, PROPERTY_VALUE_MAX - 1);
      value[PROPERTY_VALUE_MAX - 1] = '\0';
      len = (int)strlen(value);
   }
   return len;
}
#endif
