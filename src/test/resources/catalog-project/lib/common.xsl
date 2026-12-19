<?xml version="1.0" encoding="UTF-8"?>
<xsl:stylesheet version="3.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform"
                xmlns:my="urn:example:my">
  <xsl:function name="my:greet">
    <xsl:param name="who"/>
    <xsl:sequence select="'Hello, ' || $who"/>
  </xsl:function>

  <xsl:template name="banner">
    <xsl:text>== banner ==&#10;</xsl:text>
  </xsl:template>
</xsl:stylesheet>
